package com.vcoins;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Client cache for hover price charts. Pull-based: only the hovered item is requested, after a short
 * hover delay, and refreshed at most once per second while the mouse stays on it. Render thread only.
 */
final class PriceHistoryClient {
    private static final int MAX_ENTRIES = 48;
    private static final long HOVER_DELAY_MS = 120L;
    private static final long REFRESH_MS = 1_000L;
    private static final long REQUEST_TIMEOUT_MS = 2_000L;

    static final class Entry {
        final String key;
        char[] live = new char[0];
        char[] close = new char[0];
        char[] low = new char[0];
        char[] high = new char[0];
        int liveIntervalSeconds = VMarketHistory.LIVE_INTERVAL_SECONDS;
        int longIntervalSeconds = VMarketHistory.LONG_INTERVAL_SECONDS;
        long receivedAtMs;
        long requestedAtMs;
        int version;
        /** Last computed chart geometry; rebuilt only when data, range or price changes. */
        PriceChartTooltip.Geometry geometry;

        Entry(String key) {
            this.key = key;
        }

        boolean hasData() {
            return version > 0;
        }
    }

    private static final Map<String, Entry> CACHE = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, PriceHistoryClient.Entry> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private static String hoverKey;
    private static long hoverSinceMs;

    private PriceHistoryClient() {}

    /** Returns cached data for the hovered key (may be null) and schedules a refresh when due. */
    static Entry poll(String key) {
        return poll(key, true);
    }

    /** Immediate poll for an explicitly selected item in the Price History view (no hover delay). */
    static Entry pollImmediate(String key) {
        return poll(key, false);
    }

    private static Entry poll(String key, boolean withHoverDelay) {
        long now = System.currentTimeMillis();
        if (withHoverDelay && !key.equals(hoverKey)) {
            hoverKey = key;
            hoverSinceMs = now;
        }
        Entry entry = CACHE.get(key);
        boolean fresh = entry != null && entry.hasData() && now - entry.receivedAtMs < REFRESH_MS;
        boolean inFlight = entry != null && entry.requestedAtMs > entry.receivedAtMs
                && now - entry.requestedAtMs < REQUEST_TIMEOUT_MS;
        boolean hoverSettled = !withHoverDelay || (entry != null && entry.hasData()) || now - hoverSinceMs >= HOVER_DELAY_MS;
        if (!fresh && !inFlight && hoverSettled && ClientPlayNetworking.canSend(PriceHistoryRequestPayload.ID)) {
            if (entry == null) {
                entry = new Entry(key);
                CACHE.put(key, entry);
            }
            entry.requestedAtMs = now;
            ClientPlayNetworking.send(new PriceHistoryRequestPayload(key));
        }
        return entry;
    }

    static void accept(PriceHistoryPayload payload) {
        Entry entry = CACHE.get(payload.key());
        if (entry == null) {
            entry = new Entry(payload.key());
            CACHE.put(payload.key(), entry);
        }
        entry.live = payload.live();
        entry.close = payload.close();
        entry.low = payload.low();
        entry.high = payload.high();
        entry.liveIntervalSeconds = Math.max(1, payload.liveIntervalSeconds());
        entry.longIntervalSeconds = Math.max(1, payload.longIntervalSeconds());
        entry.receivedAtMs = System.currentTimeMillis();
        entry.version++;
        entry.geometry = null;
    }

    static void clear() {
        CACHE.clear();
        hoverKey = null;
    }
}
