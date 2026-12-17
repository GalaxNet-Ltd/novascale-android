// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import cc.galaxnet.novascale.nativecore.NativeEvent
import cc.galaxnet.novascale.nativecore.NativeSession
import cc.galaxnet.novascale.nativecore.NativeSessionRequest
import cc.galaxnet.novascale.nativecore.SshAuthentication
import java.io.File
import java.net.Socket

/** Drives only the disposable Core and SSH endpoint in scripts/test-herdr-core.py. */
internal object HerdrCoreChecks {
    const val username = "fixture"
    // hc clears a shell's records at the prompt. Keep this foreground fixture
    // alive so the reconnect and Inbox checks see a real blocked baseline.
    const val blockedInput = "sh -c 'sleep 1; printf \"\\033]7501;state=working:id=build\\007" +
        "\\033]7501;state=blocked:id=build:kind=permission\\007\"; read fixture'\r"
    private const val completionInput = "printf '\\033]7501;state=working\\007'; sleep 1; " +
        "printf '\\033]7501;state=done\\007\\033]7501;state=done\\007'; sleep 1\r"

    fun password(executable: String): String =
        requireNotNull(Regex("/fixture/([0-9a-f]{32})/hc").matchEntire(executable)).groupValues[1]

    fun run(port: Int, fingerprint: String, executable: String): String {
        require(port in 1..65535 && fingerprint.startsWith("SHA256:"))
        fun open(expected: String): NativeSession {
            val request = NativeSessionRequest(
                host = "herdr-core-fixture.invalid", username = username,
                authentication = SshAuthentication.Password(password(executable)), expectedHostKey = expected,
            )
            val start = NativeSession.prepareHerdrCore(request, executable)
            // API 28's fromSocket can alias the socket. Give Rust an independent descriptor.
            val owned = Socket("127.0.0.1", port).use { socket ->
                ParcelFileDescriptor.fromSocket(socket).use { it.dup() }
            }
            return owned.use { start(it.detachFd()) }
        }

        val wrong = "SHA256:" + "A".repeat(43)
        open(wrong).use { session ->
            val mismatch = session.await("host_key_changed")
            check(mismatch.fingerprint == fingerprint && mismatch.expectedFingerprint == wrong)
        }
        val coreId: String
        val terminalId: String
        open(fingerprint).use { session ->
            val inventory = checkNotNull(session.await("herdr_core_inventory").payload)
            coreId = inventory.getString("coreId")
            check(coreId.isNotBlank() && inventory.getBoolean("canCreate"))
            check(inventory.getJSONArray("terminals").length() == 0)
            check(session.createHerdrCore(coreId))
            val ready = checkNotNull(session.await("ready").payload)
            check(ready.getString("coreId") == coreId)
            terminalId = ready.getString("terminalId")
            check(terminalId.isNotBlank())
            val epoch = checkNotNull(session.herdrTerminalSnapshot().second)
            check(session.sendHerdrInput("echo NOVA_STALE\r".toByteArray(), epoch + 1000))
            session.await("herdr_input_stale")
            check(session.resize(97, 29))
            check(session.probeHerdr("fixture"))
            val health = checkNotNull(session.await("herdr_health").payload)
            check(health.getString("nonce") == "fixture" && health.getBoolean("healthy"))
            val (screen, resizedEpoch) = session.herdrTerminalSnapshot()
            check(screen.columns == 97 && screen.rowCount == 29)
            val input = "v=713; printf 'NOVA_CORE_%s\\n' \$v; stty size\r"
            check(session.sendHerdrInput(input.toByteArray(), checkNotNull(resizedEpoch)))
            session.awaitOutput("NOVA_CORE_713", "29 97")
            check(ready.getLong("epoch") == epoch && inventory.getBoolean("canUpload"))

            // Switch on the same authenticated transport, including a new parser and input epoch.
            check(session.createHerdrCore(coreId, name = "second", cwd = "/", epoch = epoch))
            val second = checkNotNull(session.await("ready").payload)
            val secondId = second.getString("terminalId")
            val next = second.getLong("epoch")
            check(next > epoch && secondId != terminalId)
            val (newScreen, freshEpoch) = session.herdrTerminalSnapshot(fresh = true)
            check(freshEpoch == next && "NOVA_CORE_713" !in newScreen.accessibleText())
            check(session.sendHerdrInput("echo NOVA_STALE\r".toByteArray(), epoch))
            session.await("herdr_input_stale")
            session.uploadFixture(coreId, secondId, epoch, next)
            // A background turn can finish on the root record. A repeated done
            // must not insert another completion before the next permission event.
            check(session.sendHerdrInput(completionInput.toByteArray(), next))
            check(session.setHerdrDisplay(improveTextContrast = true, focused = false))
            val completed = checkNotNull(session.await("herdr_core_status").payload)
            check(completed.getString("reason") == "completed" && completed.getString("recordId").isEmpty())
            check(completed.getString("coreId") == coreId && completed.getString("terminalId") == secondId)
            check(session.setHerdrDisplay(improveTextContrast = true, focused = true))
            check(session.sendHerdrInput(blockedInput.toByteArray(), next))
            val alert = checkNotNull(session.await("herdr_core_status").payload)
            check(alert.getString("reason") == "permission" && alert.getString("recordId") == "build")
            check(alert.getString("coreId") == coreId && alert.getString("terminalId") == secondId)
            check(completed.getLong("sequence") in 1L until alert.getLong("sequence"))
            check(session.attachHerdrCore(coreId, terminalId, epoch = next))
            val original = checkNotNull(session.await("ready").payload)
            check(original.getString("terminalId") == terminalId && original.getLong("epoch") > next)
            check(session.herdrTerminalSnapshot(fresh = true).second == original.getLong("epoch"))
        }
        open(fingerprint).use { session ->
            val inventory = checkNotNull(session.await("herdr_core_inventory").payload)
            check(inventory.getString("coreId") == coreId)
            val terminals = inventory.getJSONArray("terminals")
            check(terminals.length() == 2 && terminals.getJSONObject(0).getString("id") == terminalId)
            check(session.attachHerdrCore(coreId, terminalId))
            val ready = checkNotNull(session.await("ready").payload)
            check(ready.getString("coreId") == coreId && ready.getString("terminalId") == terminalId)
            // The value exists only in the original shell, and the echoed command lacks the marker.
            val input = "printf '\\033]8;;https://fixture.invalid/core\\007NOVA_CORE_RETAINED_%s\\033]8;;\\007\\n' \$v\r"
            val epoch = checkNotNull(session.herdrTerminalSnapshot().second)
            check(session.sendHerdrInput(input.toByteArray(), epoch))
            session.awaitOutput("NOVA_CORE_RETAINED_713")
            check(session.herdrTerminalSnapshot().first.rows.any { row ->
                row.links.any { it.destination() == "https://fixture.invalid/core" }
            })
        }
        return terminalId
    }

    private fun NativeSession.uploadFixture(coreId: String, target: String, stale: Long, current: Long) {
        val file = File.createTempFile("core-fixture-", ".txt")
        try {
            val bytes = "private fixture\n".toByteArray()
            file.writeBytes(bytes)
            fun send(epoch: Long) = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                uploadHerdrCore(it, coreId, target, null, epoch, 9L, "fixture.txt")
            }
            check(!send(stale))
            check(send(current))
            val receipt = checkNotNull(await("herdr_core_upload_result").payload)
            check(receipt.getBoolean("ok") && receipt.getLong("requestId") == 9L)
            check(receipt.getLong("bytes") == bytes.size.toLong() && receipt.getString("path").endsWith("/fixture.txt"))
        } finally {
            file.delete()
        }
    }

    private fun NativeSession.awaitOutput(vararg markers: String) {
        await("shell output") { event ->
            event.type == "snapshot_changed" && herdrTerminalSnapshot().first.accessibleText().let { text ->
                check("NOVA_STALE" !in text)
                markers.all { it in text }
            }
        }
    }

    private fun NativeSession.await(label: String, matches: (NativeEvent) -> Boolean = { it.type == label }): NativeEvent {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val event = pollEvent(250) ?: continue
            if (matches(event)) return event
            when (event.type) {
                "connected", "authenticated", "snapshot_changed" -> Unit
                "herdr_core_inventory" -> check(label != "host_key_changed")
                else -> error("Unexpected ${event.type} (${event.category}) while waiting for $label")
            }
        }
        error("Timed out waiting for $label")
    }
}
