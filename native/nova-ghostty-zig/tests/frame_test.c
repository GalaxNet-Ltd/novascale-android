// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
#include "nova_vt.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static uint32_t u32(const uint8_t *p) { return (uint32_t)p[0] | (uint32_t)p[1]<<8 | (uint32_t)p[2]<<16 | (uint32_t)p[3]<<24; }
static uint64_t u64(const uint8_t *p) { return u32(p) | (uint64_t)u32(p+4)<<32; }
static void feed(uintptr_t t, const char *s) { nova_ghostty_write(t, (const uint8_t *)s, strlen(s)); }
static uint8_t *frame(uintptr_t t, uint64_t known, size_t *length) {
    const uint8_t *borrowed = nova_ghostty_frame(t, known, 0, length);
    assert(borrowed && *length >= 104 && u32(borrowed) == 0x4654564e && u32(borrowed+4) == 2);
    uint8_t *copy = malloc(*length); assert(copy); memcpy(copy, borrowed, *length); return copy;
}
static void first_row(uintptr_t t, char *out, size_t capacity) {
    size_t length; uint8_t *p = frame(t, 0, &length);
    size_t offset = 80 + u32(p+28)*24;
    assert(u32(p+offset) == 0); offset += 8;
    size_t used = 0;
    for (uint32_t col = 0; col < u32(p+24); col++) {
        assert(offset+20 <= length); size_t count = u32(p+offset+16); offset += 20;
        assert(offset+count <= length);
        if (count && count < capacity-used) { memcpy(out+used, p+offset, count); used += count; }
        offset += count;
    }
    out[used] = 0; free(p);
}
static uint32_t input_modes(uintptr_t t) {
    size_t length;
    const uint8_t *p = nova_ghostty_frame(t, 0, 0, &length);
    assert(p && length >= 80);
    return u32(p + 56);
}
static void modified_keys(void) {
    uintptr_t t = nova_ghostty_create(20, 4, 100); assert(t);
    const uint32_t mode2 = 1u << 15, paste = 1u << 8, kitty = 1u << 9;
    nova_ghostty_watch_programs(t);
    feed(t, "\x1b[?2004h\x1b[>4;");
    assert(input_modes(t) == paste);
    feed(t, "2m\x1b[?4m");
    assert(input_modes(t) == (paste | mode2));
    uint8_t reply[16];
    assert(nova_ghostty_drain_pty(t, reply, sizeof(reply)) == 7 && !memcmp(reply, "\x1b[>4;2m", 7));
    feed(t, "\x1b[>1u");
    assert(input_modes(t) == (paste | mode2 | kitty));
    feed(t, "\x1b[<u\x1b[>4;1m");
    assert(input_modes(t) == paste);
    feed(t, "\x1b[>4;2m\x1b[!p");
    assert(!(input_modes(t) & mode2));
    feed(t, "\x1b[>4;2m\x1b" "c");
    assert(input_modes(t) == 0);

    // A new PTY after a multiplexer exit must negotiate its own mode.
    feed(t, "history\r\n1\r\n2\r\n3\r\n4\x1b[>4;2m\x1b]2;unfinished");
    assert(input_modes(t) == mode2);
    nova_ghostty_watch_programs(t);
    assert(input_modes(t) == 0);
    assert(!nova_ghostty_drain_pty(t, reply, sizeof(reply)));
    char text[32];
    nova_ghostty_scroll(t, -100);
    first_row(t, text, sizeof(text));
    assert(!strncmp(text, "history", 7));
    nova_ghostty_destroy(t);
}
static void shell_focus(void) {
    uintptr_t t = nova_ghostty_create(20, 4, 0); assert(t);
    uint8_t reply[16];
    nova_ghostty_shell_focus(t, 0);
    feed(t, "\x1b[?100");
    assert(!nova_ghostty_drain_pty(t, reply, sizeof(reply)));
    feed(t, "4h");
    nova_ghostty_shell_focus(t, 0);
    feed(t, "background output");
    assert(nova_ghostty_drain_pty(t, reply, sizeof(reply)) == 3 && !memcmp(reply, "\x1b[O", 3));
    nova_ghostty_shell_focus(t, 1);
    nova_ghostty_shell_focus(t, 1);
    assert(nova_ghostty_drain_pty(t, reply, sizeof(reply)) == 3 && !memcmp(reply, "\x1b[I", 3));
    feed(t, "\x1b[?1004l");
    nova_ghostty_shell_focus(t, 0);
    nova_ghostty_shell_focus(t, 1);
    assert(!nova_ghostty_drain_pty(t, reply, sizeof(reply)));
    feed(t, "\x1b[?1004h");
    nova_ghostty_reset_shell_focus(t);
    nova_ghostty_shell_focus(t, 0);
    assert(!nova_ghostty_drain_pty(t, reply, sizeof(reply)));
    nova_ghostty_destroy(t);
}
static void shell_metadata(void) {
    uintptr_t t = nova_ghostty_create(20, 4, 0); assert(t);
    NovaTerminalMetadata meta;
    NovaProgramStatus reports[3];
    nova_ghostty_watch_programs(t);
    feed(t, "ordinary output\x1b]2;fir");
    assert(!nova_ghostty_take_metadata(t, &meta));
    feed(t, "st\x1b\\\x1b]9;4;1;4");
    assert(nova_ghostty_take_metadata(t, &meta));
    assert(meta.title.length == 5 && !memcmp(meta.title.bytes, "first", 5));
    assert(meta.progress == 0 && meta.percent == -1);
    feed(t, "2\a\x1b]7501;state=working:id=one:progress=7\a\x1b]7501;state=do");
    assert(nova_ghostty_take_metadata(t, &meta) && meta.progress == 1 && meta.percent == 42);
    feed(t, "ne:id=one\a\x1b]0;second\a\x1b]7501;state=blocked:id=two:title=UGxhbg==:msg=U2VjcmV0\a\x1b]2;\a");
    assert(nova_ghostty_take_programs(t, reports, 3) == 3);
    assert(reports[0].percent == 7);
    assert(reports[1].title.length == 5 && !memcmp(reports[1].title.bytes, "first", 5));
    assert(reports[2].title.length == 4 && !memcmp(reports[2].title.bytes, "Plan", 4));
    assert(nova_ghostty_take_metadata(t, &meta) && !meta.title.length && meta.percent == 42);
    assert(!nova_ghostty_take_metadata(t, &meta));
    feed(t, "\x1b]0;new\a\x1b]9;4;4;50\a");
    assert(nova_ghostty_take_metadata(t, &meta) && meta.title.length == 3 && meta.progress == 4 && meta.percent == 50);
    feed(t, "\x1b" "c");
    assert(nova_ghostty_take_metadata(t, &meta) && !meta.title.length && !meta.progress && meta.percent == -1);
    feed(t, "\x1b]2;old\a\x1b]9;4;1;33\a\x1b]7501;state=working\a\x1b]2;partial");
    nova_ghostty_watch_programs(t);
    feed(t, " continued\a");
    assert(!nova_ghostty_take_metadata(t, &meta));
    uint8_t reply[16];
    assert(!nova_ghostty_drain_pty(t, reply, sizeof(reply)));
    feed(t, "\x1b]7501;state=done\a\x1b]9;4;2\a");
    assert(nova_ghostty_take_programs(t, reports, 3) == 1 && !reports[0].title.length);
    assert(nova_ghostty_take_metadata(t, &meta) && !meta.title.length && meta.progress == 2 && meta.percent == -1);
    nova_ghostty_destroy(t);
}
static NovaSearchResult find_text(uintptr_t t, const char *query, int direction,
                                  NovaSearchSpan *spans, size_t capacity) {
    NovaSearchResult result;
    unsigned attempts = 0;
    uint8_t status;
    do {
        status = nova_ghostty_search(t, (const uint8_t *)query, strlen(query), direction, &result, spans, capacity);
    } while (status == 2 && ++attempts < 1024);
    assert(status == 1 && result.current <= result.total && result.count <= capacity);
    size_t len;
    uint8_t *p = frame(t, 0, &len);
    assert(result.frame_revision == u64(p + 8));
    for (size_t i = 0; i < result.count; ++i) {
        assert(spans[i].row < u32(p + 28));
        assert(spans[i].start < spans[i].end && spans[i].end <= u32(p + 24));
    }
    free(p);
    return result;
}

static void terminal_search(void) {
    NovaSearchSpan spans[8];
    uintptr_t t = nova_ghostty_create(20, 3, 10000); assert(t);
    feed(t, "token one\r\nblank\r\ntoken two\r\nblank\r\nTOKEN last");
    NovaSearchResult r = find_text(t, "token", 0, spans, 8);
    assert(r.total == 3 && r.current == 1 && r.count == 2 && !r.revision);
    assert(spans[0].current && spans[0].row == 2 && !spans[0].start && spans[0].end == 5);
    assert(!spans[1].current && spans[1].row == 0);
    uint64_t revision = r.frame_revision;
    r = find_text(t, "token", 1, spans, 1);
    assert(r.current == 2 && r.count == 1 && spans[0].current && r.frame_revision == revision);
    r = find_text(t, "token", 1, spans, 8);
    assert(r.current == 3 && r.revision && r.frame_revision > revision);
    char text[32]; first_row(t, text, sizeof(text)); assert(!strncmp(text, "token one", 9));
    assert(nova_ghostty_scroll_to_bottom(t));
    r = find_text(t, "token", 0, spans, 8);
    assert(r.current == 3 && !r.revision && r.count == 2 && !spans[0].current && !spans[1].current);
    r = find_text(t, "token", 1, spans, 8);
    assert(r.current == 1 && !r.revision);
    r = find_text(t, "token", -1, spans, 8);
    assert(r.current == 3 && r.revision);
    r = find_text(t, "last", 0, spans, 8);
    assert(r.current == 1 && r.total == 1 && r.revision);
    feed(t, "\x1b[?2026h\r\x1b[2Kpartial");
    assert(nova_ghostty_search(t, (const uint8_t *)"partial", 7, 0, &r, spans, 8) == 2 && !r.count);
    assert(nova_ghostty_search(t, NULL, 0, 0, &r, NULL, 0) == 1);
    feed(t, "\r\x1b[2Kcomplete\x1b[?2026l");
    r = find_text(t, "partial", 0, spans, 8);
    assert(!r.total && !r.count && !r.current);
    r = find_text(t, "complete", 0, NULL, 0);
    assert(r.total == 1 && !r.count);
    uint8_t reply[16];
    assert(!nova_ghostty_drain_pty(t, reply, sizeof(reply)));
    nova_ghostty_destroy(t);

    // Herdr's host-owned history and alternate screens include the very
    // first cell. Verify wide characters and a soft-wrapped result too.
    for (unsigned history = 0; history <= 1; ++history) {
        t = nova_ghostty_create_bounded(8, 4, history * 2000); assert(t);
        if (history) feed(t, "\x1b[?1049h\x1b[H");
        feed(t, "猫ABCDxyZ\r\n猫下猫");
        r = find_text(t, "猫", 0, spans, 8);
        assert(r.total == 3 && r.count == 3 && spans[0].row == 2 && spans[0].start == 4 && spans[0].end == 6);
        r = find_text(t, "猫", -1, spans, 1);
        assert(r.current == 3 && !r.revision && !spans[0].row && !spans[0].start && spans[0].end == 2);
        r = find_text(t, "xyZ", 0, spans, 8);
        assert(r.total == 1 && r.count == 2 && spans[0].current && spans[1].current);
        assert(spans[0].start == 6 && spans[0].end == 8 && spans[1].row == 1 && spans[1].end == 1);
        feed(t, "\x1b[H\x1b[2J");
        r = find_text(t, "xyZ", 0, spans, 8);
        assert(!r.total && !r.count && !r.current);
        nova_ghostty_destroy(t);
    }

    t = nova_ghostty_create(8, 3, 10000); assert(t);
    feed(t, "xBCDEFGHIJK");
    r = find_text(t, "x", 0, spans, 1);
    assert(r.total == 1 && r.count == 1 && !spans[0].start && !spans[0].row);
    r = find_text(t, "ghijk", 0, spans, 8);
    assert(r.count == 2 && spans[0].start == 6 && spans[1].end == 3);
    assert(nova_ghostty_resize(t, 20, 4, 8, 16));
    r = find_text(t, "ghijk", 0, spans, 8);
    assert(r.total == 1 && r.count == 1 && spans[0].start == 6 && spans[0].end == 11);
    for (size_t i = 0; i < 7500; ++i) feed(t, "\r\nmiddle");
    r = find_text(t, "x", 0, spans, 8);
    assert(r.total == 1 && r.count == 1 && r.revision && !spans[0].start && !spans[0].row);
    r = find_text(t, "middle", -1, spans, 8);
    assert(r.total == 7500 && r.current == 7500 && spans[0].current);
    r = find_text(t, "middle", 1, spans, 8);
    assert(r.current == 1 && r.revision);
    nova_ghostty_destroy(t);
}

static const uint8_t *link_trailer(const uint8_t *p, unsigned row) {
    assert(u32(p+68) == 1);
    const uint8_t *record = p + 80 + u32(p+28)*24;
    for (unsigned i = 0; i < u32(p+60); i++) {
        const uint8_t *end = record + 8 + u32(record+4);
        if (u32(record) == row) {
            const uint8_t *cell = record + 8;
            for (unsigned col = 0; col < u32(p+24); col++) cell += 20 + u32(cell+16);
            assert(cell + 17 <= end);
            return cell;
        }
        record = end;
    }
    abort();
}
static void hyperlinks(void) {
    uintptr_t t = nova_ghostty_create(6, 3, 100); assert(t);
    const char *s = "\033]8;id=9;https://a\007界text1\033]8;;https://b\033\\B\033]8;;\033\\";
    for (; *s; s++) nova_ghostty_write(t, (const uint8_t*)s, 1);
    size_t length;
    uint8_t *f = frame(t, 0, &length);
    const uint8_t *links = link_trailer(f, 0);
    assert(u32(links) && !u32(links+4) && u32(links+8)==6 && u32(links+12)==9);
    assert(!memcmp(links+16,"https://a",9));
    links = link_trailer(f, 1);
    assert(!u32(links) && u32(links+8)==1 && !memcmp(links+16,"https://a",9));
    assert(u32(links+25)==1 && u32(links+29)==2 && !memcmp(links+37,"https://b",9));
    free(f);
    feed(t, "\033[?2026h\r\033]8;;https://c\0071\033]8;;\007");
    f = frame(t, 0, &length);
    assert(!memcmp(link_trailer(f, 1)+16,"https://a",9));
    uint64_t revision = u64(f+8);
    free(f);
    feed(t, "\033[?2026l");
    f = frame(t, revision, &length);
    assert(!memcmp(link_trailer(f, 1)+16,"https://c",9));
    free(f);
    feed(t, "\r\n\r\n");
    nova_ghostty_scroll(t, -1);
    f = frame(t, 0, &length);
    assert(!memcmp(link_trailer(f, 0)+16,"https://a",9));
    free(f);
    nova_ghostty_destroy(t);

    t = nova_ghostty_create(16, 3, 100); assert(t);
    feed(t, "\033[?1049h\033]8;;https://a\007docs\033]8;;\007");
    f = frame(t, 0, &length);
    assert(!memcmp(link_trailer(f, 0)+16, "https://a", 9));
    free(f);
    feed(t, "\033[?1049l\033[8m\033]8;;https://hidden\007secret\033]8;;\007\033[0m");
    f = frame(t, 0, &length); assert(!u32(f+68)); free(f);
    // Ghostty 1.1 uses a fixed 2048-byte OSC 8 buffer including delimiter and terminator.
    char target[2048];
    memset(target, 'x', sizeof(target) - 1);
    target[2047] = 0;
    feed(t, "\r\033]8;;"); feed(t, target); feed(t, "\007label\033]8;;\007");
    f = frame(t, 0, &length); assert(!u32(f+68)); free(f);
    target[2046] = 0;
    for (int i = 0; i < 8; i++) {
        target[0] = 'a' + i;
        feed(t, "\033]8;;"); feed(t, target); feed(t, "\007x\033]8;;\007");
    }
    f = frame(t, 0, &length);
    links = link_trailer(f, 0);
    assert(u32(links + 12) == 2046);
    // Seven targets fit the per-row budget. The eighth label still renders as text.
    assert(links + 4 + 7 * (12 + 2046) == f + 80 + 3*24 + 8 + u32(f+80+3*24+4));
    char row[32];
    first_row(t, row, sizeof(row));
    assert(!strncmp(row, "labelxxxxxxxx", 13));
    free(f);
    nova_ghostty_destroy(t);
}

int main(void) {
    hyperlinks();
    terminal_search();
    modified_keys();
    shell_focus();
    shell_metadata();
    uintptr_t t = nova_ghostty_create(20, 4, 10000); assert(t);
    nova_ghostty_watch_programs(t);
    NovaProgramStatus reports[64];
    feed(t, "\x1b]7501;state=wor");
    assert(!nova_ghostty_take_programs(t, reports, 64));
    feed(t, "king:id=job\a\x1b]7501;state=blocked:id=job:kind=auth\x1b\\");
    assert(nova_ghostty_take_programs(t, reports, 64) == 2);
    assert(reports[0].state == 1 && reports[1].state == 3 && reports[1].kind == 3);
    assert(reports[1].length == 3 && !memcmp(reports[1].id, "job", 3));
    feed(t, "\x1b]7501;?\a\x1b]7501;state=invalid\a");
    assert(!nova_ghostty_take_programs(t, reports, 64));
    for (int i = 0; i < 200; i++) feed(t, "\x1b]7501;state=working\a");
    assert(nova_ghostty_take_programs(t, reports, 64) == 64);
    feed(t, "READY");
    size_t length; uint8_t *full = frame(t, 0, &length);
    uint64_t revision = u64(full+8);
    assert(u32(full+60) == 4);
    uint8_t *clean = frame(t, revision, &length);
    assert(u32(clean+60) == 0 && u64(clean+16) == revision);
    free(clean); free(full);
    feed(t, "\x1b[2;1Hchanged");
    uint8_t *delta = frame(t, revision, &length);
    assert(u32(delta+60) == 1 && u64(delta+16) == revision);
    free(delta);
    char text[128];
    feed(t, "\x1b[1;1H\x1b[?2026h\r\x1b[2KHALF");
    first_row(t, text, sizeof(text)); assert(strncmp(text, "READY", 5) == 0);
    feed(t, "\r\x1b[2KCOMPLETE\x1b[?2026l\x1b[?2026h\r\x1b[2KINCOMPLETE");
    first_row(t, text, sizeof(text)); assert(strncmp(text, "COMPLETE", 8) == 0);
    assert(nova_ghostty_hold_remaining_ms(t) >= 0);
    struct timespec wait = {.tv_sec=1,.tv_nsec=100000000}; nanosleep(&wait, NULL);
    assert(nova_ghostty_tick(t) != 0 && nova_ghostty_hold_remaining_ms(t) == -1);
    first_row(t, text, sizeof(text)); assert(strncmp(text, "INCOMPLETE", 10) == 0);
    feed(t, "\x1b[?2026hnew");
    nova_ghostty_resize(t, 21, 4, 8, 16);
    assert(nova_ghostty_hold_remaining_ms(t) == -1);
    nova_ghostty_destroy(t);

    t = nova_ghostty_create(20, 4, 10000); assert(t);
    feed(t, "a\r\nb\r\nc\r\nd");
    full = frame(t, 0, &length); size_t full_length = length;
    revision = u64(full+8);
    feed(t, "\r\ne");
    delta = frame(t, revision, &length);
    assert(u32(delta+60) == 1 && u64(delta+16) == revision);
    for (unsigned row = 0; row < 3; row++) assert(memcmp(full+80+(row+1)*24, delta+80+row*24, 24) == 0);
    printf("Scrolling fixture packet: full=%zu bytes, delta=%zu bytes\n", full_length, length);
    free(full); free(delta);
    nova_ghostty_destroy(t);

    t = nova_ghostty_create(20, 4, 0); assert(t);
    feed(t, "\x1b_Ga=T,f=32,s=1,v=1,i=5,c=1,r=1,C=1;/wAA/w==\x1b\\");
    feed(t, "\x1b[?2026h\x1b_Ga=T,f=32,s=1,v=1,i=5,c=1,r=1,C=1;AP8A/w==\x1b\\");
    full = frame(t, 0, &length);
    size_t image = u32(full+64);
    assert(u32(full+image+16) == 1 && full[image+40] == 255 && full[image+41] == 0);
    free(full);
    feed(t, "\x1b[?2026l");
    full = frame(t, 0, &length); image = u32(full+64);
    assert(u32(full+image+16) == 1 && full[image+40] == 0 && full[image+41] == 255);
    free(full); nova_ghostty_destroy(t);

    t = nova_ghostty_create(20, 4, 0); assert(t);
    feed(t, "\x1b[4;7;31;44mX\x1b[58;2;1;2;3mY");
    full = frame(t, 0, &length);
    size_t cell = 80 + 4*24 + 8;
    assert(u32(full+cell+4) == u32(full+cell+12)); // Default underline follows inverse foreground.
    cell += 20 + u32(full+cell+16);
    assert(u32(full+cell+12) == 0xff010203); // Explicit underline color is not inverted.
    free(full); nova_ghostty_destroy(t);
    puts("PASS: C API terminal, full/delta/scrolling rows, synchronized frames and pixels, consecutive holds, idle timeout and resize release");
    return 0;
}
