// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
// Public C API find-in-terminal support. Included only by nova_vt.c.

// Charge the active search to the same auxiliary budget as frame exports.
// Very common needles can allocate one highlight per cell. Leave headroom
// for live output and detect partial results if a feed/tick hit its limit.
#define SEARCH_LIMIT (16u * 1024u * 1024u)
static void *search_alloc(void *ctx, size_t len, uint8_t alignment, uintptr_t address) {
    Terminal *t = ctx;
    void *p = len <= SEARCH_LIMIT - t->search_bytes
        ? budget_alloc(&t->auxiliary, len, alignment, address) : NULL;
    if (p) t->search_bytes += len;
    else t->search_failed = true;
    return p;
}
static void search_free(void *ctx, void *p, size_t len, uint8_t alignment, uintptr_t address) {
    Terminal *t = ctx;
    budget_free(&t->auxiliary, p, len, alignment, address);
    t->search_bytes -= len;
}
static const GhosttyAllocatorVtable search_vtable = {.alloc = search_alloc, .free = search_free};

static void clear_search(Terminal *t) {
    ghostty_search_free(t->search);
    t->search = NULL;
    t->search_failed = false;
    t->viewport_match = 0;
}

// Feed even a completed search to pick up edits, new scrollback and screen
// switches. Give the terminal lock back between batches on a large history.
static uint8_t advance_search(Terminal *t) {
    uint64_t start = now_ms();
    for (unsigned i = 0; i < 32; ++i) {
        GhosttySearchStatus status;
        if (ghostty_search_feed(t->search) != GHOSTTY_SUCCESS || t->search_failed ||
            ghostty_search_get(t->search, GHOSTTY_SEARCH_DATA_STATUS, &status) != GHOSTTY_SUCCESS) return 0;
        while (status == GHOSTTY_SEARCH_STATUS_RUNNING) {
            if (ghostty_search_tick(t->search, &status) != GHOSTTY_SUCCESS || t->search_failed) return 0;
        }
        if (status == GHOSTTY_SEARCH_STATUS_COMPLETE) return 1;
        if (now_ms() - start >= 4) break;
    }
    return 2;
}

// The viewport list can include matches on the same page outside the
// viewport. Clip in screen coordinates so a soft-wrapped match crossing
// either edge still highlights its visible part.
static void match_spans(Terminal *t, const GhosttySelection *match, uint64_t top, bool current,
                        NovaSearchResult *out, NovaSearchSpan *spans, size_t capacity) {
    GhosttySelection ordered;
    GhosttyPointCoordinate first, last;
    if (ghostty_terminal_selection_ordered(t->terminal, match, GHOSTTY_SELECTION_ORDER_FORWARD, &ordered) != GHOSTTY_SUCCESS ||
        ghostty_terminal_point_from_grid_ref(t->terminal, &ordered.start, GHOSTTY_POINT_TAG_SCREEN, &first) != GHOSTTY_SUCCESS ||
        ghostty_terminal_point_from_grid_ref(t->terminal, &ordered.end, GHOSTTY_POINT_TAG_SCREEN, &last) != GHOSTTY_SUCCESS ||
        first.y >= top + t->rows || last.y < top || first.x >= t->columns || last.x >= t->columns) return;
    // Ghostty gives inclusive endpoints. Include the trailing spacer if the
    // last grid reference is the leading cell of a wide grapheme.
    uint16_t end = last.x + 1;
    GhosttyCell cell;
    GhosttyCellWide width;
    if (end < t->columns && ghostty_grid_ref_cell(&ordered.end, &cell) == GHOSTTY_SUCCESS &&
        ghostty_cell_get(cell, GHOSTTY_CELL_DATA_WIDE, &width) == GHOSTTY_SUCCESS &&
        width == GHOSTTY_CELL_WIDE_WIDE) ++end;
    for (uint64_t y = first.y > top ? first.y : top; y <= last.y && y < top + t->rows && out->count < capacity; ++y) {
        uint16_t x0 = y == first.y ? first.x : 0, x1 = y == last.y ? end : t->columns;
        if (x0 < x1) spans[out->count++] = (NovaSearchSpan){(uint16_t)(y - top), x0, x1, current};
    }
}

static bool visible_matches(Terminal *t, uint64_t top, bool viewport_only, int32_t direction,
                            NovaSearchResult *out, NovaSearchSpan *spans, size_t capacity) {
    GhosttySelection selected = {0};
    if (!viewport_only) {
        if (ghostty_search_get(t->search, GHOSTTY_SEARCH_DATA_SELECTED_MATCH, &selected) != GHOSTTY_SUCCESS) return false;
        match_spans(t, &selected, top, true, out, spans, capacity);
        if (out->count >= capacity || out->total == 1) return true;
    }

    GhosttySelectionBuffer visible = {0};
    GhosttyResult result = ghostty_search_get(t->search, GHOSTTY_SEARCH_DATA_VIEWPORT_MATCHES, &visible);
    if (result == GHOSTTY_SUCCESS) {
        if (viewport_only) t->viewport_match = 0;
        return true;
    }
    Buffer scratch = {0};
    if (result != GHOSTTY_OUT_OF_SPACE || !visible.len || visible.len > PACKET_LIMIT / sizeof(*visible.ptr) ||
        !reserve(t, &scratch, visible.len * sizeof(*visible.ptr))) return false;
    visible.ptr = (GhosttySelection *)scratch.data;
    visible.cap = visible.len;
    result = ghostty_search_get(t->search, GHOSTTY_SEARCH_DATA_VIEWPORT_MATCHES, &visible);
    if (result == GHOSTTY_SUCCESS && visible.len && visible.len <= visible.cap) {
        if (viewport_only) {
            // On no-history screens, libghostty-vt 1.1.0 omits a match
            // ending at (0,0) from its history navigator. Its viewport
            // list includes every match on these screens, in text order.
            uint32_t current = t->viewport_match, total = (uint32_t)visible.len;
            if (current > total) current = 0;
            if (direction < 0) current = current > 1 ? current - 1 : total;
            else if (direction > 0) current = current < total ? current + 1 : 1;
            else if (!current) current = 1;
            t->viewport_match = out->current = current;
            out->total = total;
            selected = visible.ptr[total - current];
            match_spans(t, &selected, top, true, out, spans, capacity);
        }
        for (size_t i = 0; i < visible.len && out->count < capacity; ++i) {
            bool same = false;
            if (ghostty_terminal_selection_equal(t->terminal, &selected, &visible.ptr[i], &same) == GHOSTTY_SUCCESS && !same)
                match_spans(t, &visible.ptr[i], top, false, out, spans, capacity);
        }
    }
    // No untracked grid reference survives this call.
    discard(t, &scratch);
    return result == GHOSTTY_SUCCESS && visible.len <= visible.cap;
}

uint8_t nova_ghostty_search(uintptr_t handle, const uint8_t *query, size_t length,
                           int32_t direction, NovaSearchResult *out,
                           NovaSearchSpan *spans, size_t capacity) {
    Terminal *t = (Terminal *)handle;
    if (!t || !out) return 0;
    *out = (NovaSearchResult){0};
    if (!length) {
        clear_search(t);
        out->frame_revision = t->frame_revision;
        return 1;
    }
    if (!query || length > 1024 || direction < -1 || direction > 1 || (capacity && !spans)) goto fail;
    if (t->held) return 2; // Search must never expose a half-written frame.

    GhosttyString previous = {0}, needle = {query, length};
    if (t->search && (ghostty_search_get(t->search, GHOSTTY_SEARCH_DATA_NEEDLE, &previous) != GHOSTTY_SUCCESS ||
        previous.len != length || memcmp(previous.ptr, query, length))) clear_search(t);
    if (!t->search) {
        t->search_allocator = (GhosttyAllocator){t, &search_vtable};
        if (ghostty_search_new(&t->search_allocator, &t->search, t->terminal) != GHOSTTY_SUCCESS ||
            ghostty_search_set(t->search, GHOSTTY_SEARCH_OPT_NEEDLE, &needle) != GHOSTTY_SUCCESS) goto fail;
        t->search_fresh = true;
    }
    GhosttyTerminalScreen screen;
    if (ghostty_terminal_get(t->terminal, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen) != GHOSTTY_SUCCESS) goto fail;
    if (!t->has_history || screen == GHOSTTY_TERMINAL_SCREEN_ALTERNATE) {
        if (ghostty_search_feed(t->search) != GHOSTTY_SUCCESS || t->search_failed ||
            !visible_matches(t, 0, true, direction, out, spans, capacity)) goto fail;
        goto done;
    }
    uint8_t progress = advance_search(t);
    if (!progress) goto fail;
    if (progress == 2) return 2;

    size_t total = 0, index = 0;
    GhosttyTerminalScrollbar viewport;
    if (ghostty_search_get(t->search, GHOSTTY_SEARCH_DATA_TOTAL_MATCHES, &total) != GHOSTTY_SUCCESS ||
        total > UINT32_MAX || ghostty_terminal_get(t->terminal, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &viewport) != GHOSTTY_SUCCESS) goto fail;
    if (total) {
        GhosttyResult selected = ghostty_search_get(t->search, GHOSTTY_SEARCH_DATA_SELECTED_INDEX, &index);
        if (direction || selected == GHOSTTY_NO_VALUE) {
            // Only an explicit navigation or a new query can move the user.
            GhosttySearchScroll scroll = (direction || t->search_fresh) ? GHOSTTY_SEARCH_SCROLL_IF_NEEDED : GHOSTTY_SEARCH_SCROLL_NONE;
            if (ghostty_search_set(t->search, GHOSTTY_SEARCH_OPT_SELECT_SCROLL, &scroll) != GHOSTTY_SUCCESS) goto fail;
            uint64_t top = viewport.offset;
            GhosttyResult moved = direction < 0 ? ghostty_search_select_prev(t->search) : ghostty_search_select_next(t->search);
            if (moved != GHOSTTY_SUCCESS || t->search_failed ||
                ghostty_terminal_get(t->terminal, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &viewport) != GHOSTTY_SUCCESS) goto fail;
            if (viewport.offset != top) {
                t->needs_capture = true;
                out->revision = ++t->event_revision;
                if (ghostty_search_feed(t->search) != GHOSTTY_SUCCESS || t->search_failed) goto fail;
            }
            selected = ghostty_search_get(t->search, GHOSTTY_SEARCH_DATA_SELECTED_INDEX, &index);
        }
        if (selected != GHOSTTY_SUCCESS || index >= total) goto fail;
        out->current = (uint32_t)index + 1;
        out->total = (uint32_t)total;
        if (capacity && !visible_matches(t, viewport.offset, false, direction, out, spans, capacity)) goto fail;
    }
done:
    t->search_fresh = false;
    if ((t->needs_capture || t->capture_failed) && !capture(t)) goto fail;
    out->frame_revision = t->frame_revision;
    return 1;
fail:
    clear_search(t);
    *out = (NovaSearchResult){0};
    return 0;
}
