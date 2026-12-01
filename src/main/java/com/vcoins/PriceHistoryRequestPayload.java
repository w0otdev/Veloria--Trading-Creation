package com.vcoins;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Client asks for the price history of the market key it is currently hovering. */
public record PriceHistoryRequestPayload(String key) implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<PriceHistoryRequestPayload> ID =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath(VCoinsMod.MOD_ID, "price_history_request"));

    public static final StreamCodec<RegistryFriendlyByteBuf, PriceHistoryRequestPayload> CODEC = StreamCodec.of(
            (buf, payload) -> buf.writeUtf(payload.key(), VMarketHistory.MAX_KEY_LENGTH),
            buf -> new PriceHistoryRequestPayload(buf.readUtf(VMarketHistory.MAX_KEY_LENGTH))
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return ID;
    }
}
