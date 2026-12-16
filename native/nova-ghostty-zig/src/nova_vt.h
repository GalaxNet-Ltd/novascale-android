// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
#ifndef NOVA_VT_H
#define NOVA_VT_H
#include <stddef.h>
#include <stdint.h>

// All calls for a handle are serialized by its Rust owner. Returned buffers
// belong to the handle and must be copied before another call mutates it.
uintptr_t nova_ghostty_create(uint32_t columns, uint32_t rows, uint32_t history);
uintptr_t nova_ghostty_create_bounded(uint32_t columns, uint32_t rows, uint32_t history);
void nova_ghostty_destroy(uintptr_t handle);
uint64_t nova_ghostty_write(uintptr_t handle, const uint8_t *bytes, size_t length);
void nova_ghostty_shell_focus(uintptr_t handle, uint8_t focused);
void nova_ghostty_reset_shell_focus(uintptr_t handle);
uint64_t nova_ghostty_resize(uintptr_t handle, uint32_t columns, uint32_t rows,
                           uint32_t cell_width, uint32_t cell_height);
uint64_t nova_ghostty_scroll(uintptr_t handle, int32_t rows);
uint64_t nova_ghostty_scroll_to_bottom(uintptr_t handle);
// Search is local to the terminal, independent of the packed frame format.
// current is 1-based, newest match first, or zero when there are no matches.
// revision is nonzero only if the search scrolled the terminal. Only draw
// the spans over frame_revision. Rows and [start, end) columns are zero-based.
typedef struct {
    uint64_t revision, frame_revision;
    uint32_t current, total, count;
} NovaSearchResult;
typedef struct {
    uint16_t row, start, end, current;
} NovaSearchSpan;
// A new UTF-8 query (max 1024 bytes) selects the newest result. Resubmit
// with direction 0 to refresh, +1 for older, -1 for newer. Empty query frees
// the search. Returns 1 on success, 0 on failure, 2 to retry the same request
// after yielding the lock. Selected spans are first when space is limited.
uint8_t nova_ghostty_search(uintptr_t handle, const uint8_t *query, size_t length,
                           int32_t direction, NovaSearchResult *out,
                           NovaSearchSpan *spans, size_t capacity);
uint64_t nova_ghostty_set_theme(uintptr_t handle, uint32_t foreground,
                              uint32_t background, uint32_t cursor,
                              const uint32_t *palette, size_t count);
size_t nova_ghostty_drain_pty(uintptr_t handle, uint8_t *out, size_t capacity);
// Clipboard writes are already decoded UTF-8 by the public VT API.
size_t nova_ghostty_take_clipboard(uintptr_t handle, uint8_t *out, size_t capacity);
// Bounded copies of borrowed VT strings. Never copy program messages or app names.
typedef struct {
    uint16_t length;
    uint8_t bytes[1024];
} NovaTitle;
typedef struct {
    NovaTitle title;
    uint8_t progress;
    int8_t percent;
} NovaTerminalMetadata;
typedef struct {
    uint8_t state, kind, length;
    int8_t percent;
    uint8_t id[128];
    NovaTitle title;
} NovaProgramStatus;
void nova_ghostty_watch_programs(uintptr_t handle);
uint8_t nova_ghostty_take_metadata(uintptr_t handle, NovaTerminalMetadata *out);
size_t nova_ghostty_take_programs(uintptr_t handle, NovaProgramStatus *out, size_t capacity);
const uint8_t *nova_ghostty_snapshot(uintptr_t handle, uint64_t images, size_t *length);
const uint8_t *nova_ghostty_frame(uintptr_t handle, uint64_t frame, uint64_t images, size_t *length);
// -1 means no hold. The runtime sleeps only while a hold has a deadline.
int64_t nova_ghostty_hold_remaining_ms(uintptr_t handle);
uint64_t nova_ghostty_tick(uintptr_t handle);
#endif
