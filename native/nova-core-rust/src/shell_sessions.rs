// NovaScale for Android
// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Optional CLI clients inside an ordinary SSH tab. No probe text or command
//! strings enter the terminal's interactive input.
use crate::herdr_transport::{discovery, exec_collect, parse_discovery, valid_name};
use crate::model::{
    Command, CoreEvent, ShellOptions, ShellTarget, ShellTool, StartRequest, TerminalThemeConfig,
};
use crate::session::{EventSender, HostKeyHandler, SessionError, emit};
use crate::shell_herdr::Observer;
use crate::terminal::TerminalState;
use russh::{Channel, ChannelMsg, client};
use serde_json::json;
use std::collections::{BTreeMap, HashSet};
use std::sync::Mutex;
use std::time::Duration;
use tokio::sync::mpsc;
use tokio::time::{Instant, timeout, timeout_at};
use tokio_util::sync::CancellationToken;

type Connection = client::Handle<HostKeyHandler>;
type Pty = Channel<client::Msg>;

pub(crate) struct Opened {
    pub channel: Pty,
    pub target: Option<ShellTarget>,
    pub observer: Observer,
}

struct Sessions<T> {
    path: String,
    entries: BTreeMap<String, T>,
}

#[derive(PartialEq, Eq)]
struct TmuxIdentity {
    id: u32,
    server_pid: u32,
    created: u64,
}

#[derive(Default)]
struct Choices {
    tmux: Option<Sessions<TmuxIdentity>>,
    herdr: Option<Sessions<bool>>,
}

impl ShellOptions {
    fn probe_enabled(&self) -> bool {
        (self.tmux || self.herdr)
            && self
                .resume
                .as_ref()
                .is_none_or(|r| r.tool != ShellTool::Plain)
    }
}

impl Sessions<TmuxIdentity> {
    fn matches_target(&self, name: &str, fresh: &Self) -> bool {
        self.path == fresh.path
            && self
                .entries
                .get(name)
                .is_some_and(|old| fresh.entries.get(name) == Some(old))
    }
}

fn valid_tmux_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 256
        && !name.contains(['.', ':'])
        && !name.chars().any(char::is_control)
}

pub(crate) fn quote(value: &str) -> String {
    // A login shell such as fish can interpret backslashes inside single
    // quotes. Escape them between quoted spans, including in nested scripts.
    value
        .split('\\')
        .map(crate::herdr_transport::quote)
        .collect::<Vec<_>>()
        .join("\\\\")
}

fn tmux_probe(path: &str) -> Option<String> {
    let lookup = if path.is_empty() {
        r#"p=$(command -v tmux 2>/dev/null || true)
if [ -z "$p" ]; then
    for c in "$HOME/.local/bin/tmux" "$HOME/.homebrew/bin/tmux" /opt/homebrew/bin/tmux /usr/local/bin/tmux /opt/local/bin/tmux /usr/bin/tmux /bin/tmux; do
        if [ -x "$c" ]; then p=$c; break; fi
    done
fi"#.to_owned()
    } else if path.starts_with('/') && path.len() < 4096 && !path.chars().any(char::is_control) {
        format!("p={}", quote(path))
    } else {
        return None;
    };
    // list-sessions uses status 1 for both an absent server and actual
    // failures. Only recognized absent-server diagnostics allow creation.
    Some(format!(
        r#"LC_ALL=C; export LC_ALL
{lookup}
[ -f "$p" ] && [ -x "$p" ] || exit 127
printf '\036NOVA_TMUX_V1\037%s\036NOVA_SESSIONS_V1\037' "$p"
rows=$("$p" -u list-sessions -F '#{{session_id}}:#{{pid}}:#{{session_created}}:#{{session_name}}' 2>&1)
status=$?
if [ "$status" = 0 ]; then
    if [ -n "$rows" ]; then printf '%s\n' "$rows"; fi
elif [ "$status" = 1 ]; then
    case "$rows" in
        'no server running on '*|'error connecting to '*'(No such file or directory)'|'error connecting to '*'(Connection refused)') ;;
        *) exit 1;;
    esac
else exit 1; fi"#
    ))
}

fn parse_tmux(bytes: &[u8]) -> Option<Sessions<TmuxIdentity>> {
    let (banner, rest) = std::str::from_utf8(bytes)
        .ok()?
        .split_once("\x1eNOVA_TMUX_V1\x1f")?;
    let (path, rows) = rest.split_once("\x1eNOVA_SESSIONS_V1\x1f")?;
    if banner.len() > 16 * 1024
        || !path.starts_with('/')
        || path.len() >= 4096
        || path.chars().any(char::is_control)
    {
        return None;
    }
    let mut entries = BTreeMap::new();
    let mut ids = HashSet::new();
    for row in rows.split_terminator('\n') {
        let mut fields = row.strip_prefix('$')?.splitn(4, ':');
        let identity = TmuxIdentity {
            id: fields.next()?.parse().ok()?,
            server_pid: fields.next()?.parse().ok()?,
            created: fields.next()?.parse().ok()?,
        };
        let name = fields.next()?;
        if !valid_tmux_name(name)
            || entries.len() >= 1024
            || !ids.insert(identity.id)
            || entries.insert(name.to_owned(), identity).is_some()
        {
            return None;
        }
    }
    Some(Sessions {
        path: path.to_owned(),
        entries,
    })
}

fn parse_herdr(bytes: &[u8]) -> Option<Sessions<bool>> {
    let (path, data) = parse_discovery(bytes).ok()?;
    if !path.starts_with('/') {
        return None;
    }
    // Keep stopped rows for duplicate checks, never for attachment.
    let entries = data["sessions"]
        .as_array()?
        .iter()
        .map(|row| Some((row["name"].as_str()?.to_owned(), row["running"].as_bool()?)))
        .collect::<Option<_>>()?;
    Some(Sessions { path, entries })
}

async fn probe(
    session: &Connection,
    script: Option<String>,
    cancel: &CancellationToken,
) -> Option<Vec<u8>> {
    let command = format!("exec /bin/sh -c {}", quote(&script?));
    exec_collect(session, command, cancel).await.ok()
}

impl Choices {
    async fn discover(
        session: &Connection,
        options: &ShellOptions,
        cancel: &CancellationToken,
    ) -> Self {
        let mut choices = Self::default();
        // Sequential execs also work on hosts with a single session slot.
        if options.tmux {
            choices.tmux = probe(session, tmux_probe(&options.tmux_path), cancel)
                .await
                .as_deref()
                .and_then(parse_tmux);
        }
        if options.herdr {
            choices.herdr = probe(session, discovery(&options.herdr_path), cancel)
                .await
                .as_deref()
                .and_then(parse_herdr);
        }
        choices
    }

    fn publish(&self, events: &EventSender, failure: Option<&str>) {
        let mut payload = json!({});
        if let Some(tmux) = &self.tmux {
            payload["tmux"] = json!(tmux.entries.keys().collect::<Vec<_>>());
        }
        if let Some(herdr) = &self.herdr {
            payload["herdr"] = json!(
                herdr
                    .entries
                    .iter()
                    .filter_map(|(name, running)| running.then_some(name))
                    .collect::<Vec<_>>()
            );
        }
        if let Some(reason) = failure {
            payload["failure"] = json!(reason);
        }
        let mut event = CoreEvent::named("shell_choices");
        event.payload = Some(&payload);
        emit(events, event);
    }

    fn herdr_command(&self, name: &str) -> Option<String> {
        let path = &self.herdr.as_ref()?.path;
        let separator = if name.starts_with('-') { "=" } else { " " };
        valid_name(name)
            .then(|| format!("exec {} --session{separator}{}", quote(path), quote(name)))
    }

    fn command(&self, target: &ShellTarget, create: bool) -> Result<String, &'static str> {
        let name = &target.name;
        match target.tool {
            ShellTool::Plain => Err("invalid"),
            ShellTool::Tmux => {
                let tmux = self.tmux.as_ref().ok_or("missing")?;
                let bin = quote(&tmux.path);
                if !create {
                    // Even "=name" treats leading $ as a session ID. Resolve the
                    // exact byte-for-byte name in the inventory instead.
                    let id = tmux.entries.get(name).ok_or("missing")?.id;
                    return Ok(format!("exec {bin} -u attach-session -t '${id}'"));
                }
                if !valid_tmux_name(name) || name.contains('\\') {
                    return Err("invalid");
                }
                if tmux.entries.contains_key(name) {
                    return Err("duplicate");
                }
                // tmux expands formats in -s and treats a final semicolon as
                // a command separator, even inside a shell-quoted argument.
                let mut literal = name.replace('#', "##");
                if literal.ends_with(';') {
                    literal.insert(literal.len() - 1, '\\');
                }
                Ok(format!("exec {bin} -u new-session -s {}", quote(&literal)))
            }
            ShellTool::Herdr => {
                let herdr = self.herdr.as_ref().ok_or("missing")?;
                let command = self.herdr_command(name).ok_or("invalid")?;
                match (create, herdr.entries.get(name)) {
                    (true, Some(_)) => return Err("duplicate"),
                    (false, Some(true)) | (true, None) => {}
                    _ => return Err("missing"),
                }
                let action = if create { "" } else { " client" };
                Ok(format!("{command}{action}"))
            }
        }
    }
}

async fn acknowledge(channel: &mut Pty) -> Result<(), SessionError> {
    loop {
        match channel.wait().await {
            Some(ChannelMsg::Success) => return Ok(()),
            Some(ChannelMsg::WindowAdjusted { .. }) => {}
            _ => return Err(SessionError::Channel),
        }
    }
}

pub(crate) async fn open_pty(
    session: &Connection,
    request: &StartRequest,
    command: Option<String>,
) -> Result<Pty, SessionError> {
    let deadline = Instant::now() + Duration::from_secs(15);
    let mut channel = timeout_at(deadline, session.channel_open_session())
        .await
        .map_err(|_| SessionError::Channel)?
        .map_err(|_| SessionError::Channel)?;
    let startup = async {
        channel
            .request_pty(
                true,
                &request.terminal,
                request.columns,
                request.rows,
                0,
                0,
                &[],
            )
            .await
            .map_err(|_| SessionError::Channel)?;
        if let Some(command) = command {
            acknowledge(&mut channel).await?;
            channel
                .exec(true, command)
                .await
                .map_err(|_| SessionError::Channel)?;
            acknowledge(&mut channel).await?;
        } else {
            channel
                .request_shell(true)
                .await
                .map_err(|_| SessionError::Channel)?;
        }
        Ok::<_, SessionError>(())
    };
    if !matches!(timeout_at(deadline, startup).await, Ok(Ok(()))) {
        let _ = timeout(Duration::from_secs(1), channel.close()).await;
        return Err(SessionError::Channel);
    }
    Ok(channel)
}

async fn select(
    session: &mut Connection,
    request: &mut StartRequest,
    terminal: &Mutex<TerminalState>,
    commands: &mut mpsc::Receiver<Command>,
) -> Result<(ShellTarget, bool), SessionError> {
    loop {
        let command = tokio::select! {
            _ = &mut *session => return Err(SessionError::Connection),
            command = commands.recv() => command,
        };
        match command {
            Some(Command::ShellSelect { tool, name, create }) => {
                return Ok((ShellTarget { tool, name }, create));
            }
            Some(Command::Resize {
                columns,
                rows,
                cell_width,
                cell_height,
            }) if (20..=500).contains(&columns) && (5..=300).contains(&rows) => {
                request.columns = columns;
                request.rows = rows;
                terminal
                    .lock()
                    .expect("terminal state poisoned")
                    .resize_with_metrics(
                        columns,
                        rows,
                        cell_width.clamp(1, 512),
                        cell_height.clamp(1, 512),
                    );
            }
            Some(Command::TerminalTheme {
                foreground,
                background,
                cursor,
                ansi,
            }) => {
                let theme = TerminalThemeConfig {
                    foreground,
                    background,
                    cursor,
                    ansi,
                };
                if theme.is_valid() {
                    terminal
                        .lock()
                        .expect("terminal state poisoned")
                        .set_theme(&theme);
                }
            }
            None | Some(Command::Close) => return Err(SessionError::Channel),
            _ => {} // Never replay input typed while the dialog is visible.
        }
    }
}

pub(crate) async fn start(
    session: &mut Connection,
    request: &mut StartRequest,
    terminal: &Mutex<TerminalState>,
    commands: &mut mpsc::Receiver<Command>,
    events: &EventSender,
    cancel: &CancellationToken,
) -> Result<Opened, SessionError> {
    if let Some(mut options) = request
        .shell_options
        .take()
        .filter(ShellOptions::probe_enabled)
    {
        let mut choices = Choices::discover(session, &options, cancel).await;
        let mut failure = None;
        while choices.tmux.is_some() || choices.herdr.is_some() {
            let from_picker = options.resume.is_none();
            let (target, create) = if let Some(target) = options.resume.take() {
                (target, false)
            } else {
                choices.publish(events, failure);
                select(session, request, terminal, commands).await?
            };
            if target.tool == ShellTool::Plain {
                break;
            }
            // A tmux server can restart and reuse numeric IDs while the
            // picker is open. Bind the user's tap to the original identity.
            if from_picker
                && !create
                && target.tool == ShellTool::Tmux
                && let Some(listed) = &choices.tmux
            {
                let Some(fresh) = probe(session, tmux_probe(&options.tmux_path), cancel)
                    .await
                    .as_deref()
                    .and_then(parse_tmux)
                else {
                    failure = Some("attach");
                    continue;
                };
                let same = listed.matches_target(&target.name, &fresh);
                choices.tmux = Some(fresh);
                if !same {
                    failure = Some("missing");
                    continue;
                }
            }
            // Herdr's default launcher can attach to an existing session.
            // Check stopped and running names again after time in the picker.
            if create && target.tool == ShellTool::Herdr && choices.herdr.is_some() {
                let Some(fresh) = probe(session, discovery(&options.herdr_path), cancel)
                    .await
                    .as_deref()
                    .and_then(parse_herdr)
                else {
                    failure = Some("create");
                    continue;
                };
                choices.herdr = Some(fresh);
            }
            let command = match choices.command(&target, create) {
                Ok(command) => command,
                Err(reason) => {
                    failure = Some(reason);
                    continue;
                }
            };
            match open_pty(session, request, Some(command)).await {
                Ok(channel) => {
                    let observer = match target.tool {
                        ShellTool::Herdr => choices
                            .herdr_command(&target.name)
                            .map(|command| Observer::new(command, create))
                            .unwrap_or_default(),
                        _ => Observer::default(),
                    };
                    return Ok(Opened {
                        channel,
                        target: Some(target),
                        observer,
                    });
                }
                Err(_) if session.is_closed() => return Err(SessionError::Connection),
                Err(_) => failure = Some(if create { "create" } else { "attach" }),
            }
        }
    }
    Ok(Opened {
        channel: open_pty(session, request, None).await?,
        target: None,
        observer: Observer::default(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;
    use std::process::Command as Process;

    fn target(tool: ShellTool, name: &str) -> ShellTarget {
        ShellTarget {
            tool,
            name: name.into(),
        }
    }

    fn tmux(rows: &str) -> Option<Sessions<TmuxIdentity>> {
        parse_tmux(
            format!("welcome\n\x1eNOVA_TMUX_V1\x1f/bin/tmux\x1eNOVA_SESSIONS_V1\x1f{rows}")
                .as_bytes(),
        )
    }

    fn herdr(rows: &str) -> Option<Sessions<bool>> {
        parse_herdr(
            format!(
                "\x1eNOVA_EXEC_V1\x1f/bin/herdr\x1eNOVA_SESSIONS_V1\x1f{{\"sessions\":{rows}}}"
            )
            .as_bytes(),
        )
    }

    #[test]
    fn default_and_plain_resume_do_not_probe() {
        let old: StartRequest = serde_json::from_value(json!({
            "host":"host", "username":"user","authentication":{"type":"none"}
        }))
        .unwrap();
        assert!(old.shell_options.is_none());
        assert!(!ShellOptions::default().probe_enabled());
        let mut options: ShellOptions = serde_json::from_value(json!({
            "tmux":true,"tmuxPath":"/bin/tmux","resume":{"tool":"plain","name":""}
        }))
        .unwrap();
        assert!(!options.probe_enabled());
        options.resume = Some(target(ShellTool::Tmux, "work"));
        assert!(options.probe_enabled());
        let select: Command = serde_json::from_value(json!({
            "type":"shell_select","tool":"herdr","name":"dev","create":true
        }))
        .unwrap();
        assert!(matches!(
            select,
            Command::ShellSelect {
                tool: ShellTool::Herdr,
                create: true,
                ..
            }
        ));
        let input: Command =
            serde_json::from_value(json!({"type":"input","base64":"YQ=="})).unwrap();
        assert!(matches!(input, Command::Input { shell_epoch: 0, .. }));
    }

    #[test]
    fn tmux_matches_exact_names_in_the_same_server() {
        let rows = "$0:35:100:work demo\n$7:35:104:$0\n";
        let choices = Choices {
            tmux: tmux(rows),
            ..Default::default()
        };
        assert_eq!(
            choices.command(&target(ShellTool::Tmux, "work"), false),
            Err("missing")
        );
        assert_eq!(
            choices
                .command(&target(ShellTool::Tmux, "$0"), false)
                .unwrap(),
            "exec '/bin/tmux' -u attach-session -t '$7'"
        );
        assert_eq!(
            choices.command(&target(ShellTool::Tmux, "work demo"), true),
            Err("duplicate")
        );
        let original = choices.tmux.unwrap();
        assert!(original.matches_target("work demo", &tmux(rows).unwrap()));
        for changed in [
            "",
            "$0:35:100:other\n",
            "$0:36:100:work demo\n",
            "$0:35:101:work demo\n",
            "$4:35:100:work demo\n",
        ] {
            assert!(!original.matches_target("work demo", &tmux(changed).unwrap()));
        }
    }

    #[test]
    fn malformed_or_ambiguous_lists_fail_closed() {
        for rows in [
            "bad",
            "$0:2:3:\n",
            "$0:2:3:a\n$0:2:3:b\n",
            "$0:2:3:a\n$7:2:4:a\n",
            "$1:1:1:q\tbad\n",
            "$1:1:2:a:b\n",
            "$1:1:2:bad.name\n",
        ] {
            assert!(tmux(rows).is_none());
        }
        for rows in [
            r#"[{"name":"a","running":true},{"name":"a","running":false}]"#,
            r#"[{"name":"../a","running":true}]"#,
            r#"[{"name":"dev","running":null}]"#,
        ] {
            assert!(herdr(rows).is_none());
        }
        assert!(tmux_probe("tmux --arg").is_none());
        assert!(tmux_probe("/tmp/tmux\nboom").is_none());
        assert!(!valid_tmux_name(&"界".repeat(86)));
    }

    #[test]
    fn only_running_herdr_clients_are_offered_and_stopped_names_are_reserved() {
        let choices = Choices {
            tmux: tmux(""),
            herdr: herdr(r#"[{"name":"dev","running":true},{"name":"idle","running":false}]"#),
        };
        let (sender, receiver) = std::sync::mpsc::channel();
        choices.publish(
            &EventSender::Ordinary(sender, Default::default()),
            Some("missing"),
        );
        let event: serde_json::Value = serde_json::from_str(&receiver.recv().unwrap()).unwrap();
        assert_eq!(event["type"], "shell_choices");
        assert_eq!(
            event["payload"],
            json!({"tmux":[],"herdr":["dev"],"failure":"missing"})
        );
        let command = |name, create| choices.command(&target(ShellTool::Herdr, name), create);
        assert_eq!(command("idle", true), Err("duplicate"));
        assert_eq!(command("idle", false), Err("missing"));
        assert_eq!(command("gone", false), Err("missing"));
        assert_eq!(
            command("dev", false).unwrap(),
            "exec '/bin/herdr' --session 'dev' client"
        );
        assert_eq!(
            command("new", true).unwrap(),
            "exec '/bin/herdr' --session 'new'"
        );
        assert_eq!(command("bad;command", true), Err("invalid"));
    }

    #[test]
    fn untrusted_path_and_name_are_single_arguments() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("tmux\\'; touch injected; '");
        std::fs::write(&path, "#!/bin/sh\nif [ \"$2\" = list-sessions ]; then echo 'no server running on fixture' >&2; exit 1; fi\nprintf '%s\\n' \"$@\"\n").unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o700)).unwrap();
        let run = |command| {
            Process::new("/bin/sh")
                .arg("-c")
                .arg(command)
                .current_dir(dir.path())
                .output()
                .unwrap()
        };
        let script = tmux_probe(path.to_str().unwrap()).unwrap();
        let list = run(format!("exec /bin/sh -c {}", quote(&script)));
        assert!(list.status.success());
        let choices = Choices {
            tmux: parse_tmux(&list.stdout),
            ..Default::default()
        };
        let name = "x'; touch injected; echo '$(touch injected) #(touch injected);";
        let create = choices
            .command(&target(ShellTool::Tmux, name), true)
            .unwrap();
        let output = run(create);
        assert!(output.status.success());
        assert_eq!(
            String::from_utf8(output.stdout).unwrap(),
            "-u\nnew-session\n-s\nx'; touch injected; echo '$(touch injected) ##(touch injected)\\;\n"
        );
        assert!(!dir.path().join("injected").exists());
    }
}
