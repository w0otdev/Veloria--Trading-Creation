package com.vcoins;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Price history for one market key. Values are 16-bit fixed-point multipliers
 * ({@link VMarketHistory#QUANT_SCALE}); the client multiplies by the stack's reference price.
 * Series are delta + zig-zag varint encoded, so a full 240-point series is usually 250-500 bytes.
 */
public record PriceHistoryPayload(
        String key,
        int liveIntervalSeconds,
        long liveLatestEpoch,
        char[] live,
        int longIntervalSeconds,
        long longLatestEpoch,
        char[] close,
        char[] low,
        char[] high
) implements CustomPacketPayload {
    private static final int MAX_POINTS = 1024;

    public static final CustomPacketPayload.Type<PriceHistoryPayload> ID =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath(VCoinsMod.MOD_ID, "price_history"));

    public static final StreamCodec<RegistryFriendlyByteBuf, PriceHistoryPayload> CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(p.key(), VMarketHistory.MAX_KEY_LENGTH);
                buf.writeVarInt(p.liveIntervalSeconds());
                buf.writeVarLong(p.liveLatestEpoch());
                writeSeries(buf, p.live());
                buf.writeVarInt(p.longIntervalSeconds());
                buf.writeVarLong(p.longLatestEpoch());
                writeSeries(buf, p.close());
                // Candle extremes are sent as non-negative distances from the close.
                for (int i = 0; i < p.close().length; i++) {
                    buf.writeVarInt(Math.max(0, p.close()[i] - p.low()[i]));
                    buf.writeVarInt(Math.max(0, p.high()[i] - p.close()[i]));
                }
            },
            buf -> {
                String key = buf.readUtf(VMarketHistory.MAX_KEY_LENGTH);
                int liveInterval = buf.readVarInt();
                long liveLatest = buf.readVarLong();
                char[] live = readSeries(buf);
                int longInterval = buf.readVarInt();
                long longLatest = buf.readVarLong();
                char[] close = readSeries(buf);
                char[] low = new char[close.length];
                char[] high = new char[close.length];
                for (int i = 0; i < close.length; i++) {
                    low[i] = (char) Math.clamp(close[i] - (long) buf.readVarInt(), 0L, 65_535L);
                    high[i] = (char) Math.clamp(close[i] + (long) buf.readVarInt(), 0L, 65_535L);
                }
                return new PriceHistoryPayload(key, liveInterval, liveLatest, live, longInterval, longLatest, close, low, high);
            }
    );

    private static void writeSeries(FriendlyByteBuf buf, char[] values) {
        buf.writeVarInt(values.length);
        int previous = 0;
        for (char value : values) {
            int delta = value - previous;
            buf.writeVarInt((delta << 1) ^ (delta >> 31));
            previous = value;
        }
    }

    private static char[] readSeries(FriendlyByteBuf buf) {
        int length = buf.readVarInt();
        if (length < 0 || length > MAX_POINTS) {
            throw new IllegalArgumentException("Price history too long: " + length);
        }
        char[] values = new char[length];
        int previous = 0;
        for (int i = 0; i < length; i++) {
            int zigzag = buf.readVarInt();
            int delta = (zigzag >>> 1) ^ -(zigzag & 1);
            previous = Math.clamp(previous + delta, 0, 65_535);
            values[i] = (char) previous;
        }
        return values;
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return ID;
    }
}
