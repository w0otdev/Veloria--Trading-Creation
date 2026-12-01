package com.vcoins;

import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

/**
 * Server-authoritative notification when a player forges/buys a Gift Chest or unseals one
 * (either inside {@link VGiftBoxMenu} or by right-clicking a physical chest in hand).
 */
public record GiftBoxEventPayload(
        boolean opened,
        int tier,
        int quality,
        List<ItemStack> rewards,
        long totalValue
) implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<GiftBoxEventPayload> ID =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath(VCoinsMod.MOD_ID, "gift_box_event"));

    public static final StreamCodec<RegistryFriendlyByteBuf, GiftBoxEventPayload> CODEC = StreamCodec.of(
            (buf, payload) -> {
                buf.writeBoolean(payload.opened());
                buf.writeVarInt(payload.tier());
                buf.writeVarInt(payload.quality());
                ItemStack.OPTIONAL_LIST_STREAM_CODEC.encode(buf, payload.rewards());
                buf.writeVarLong(payload.totalValue());
            },
            buf -> new GiftBoxEventPayload(
                    buf.readBoolean(),
                    buf.readVarInt(),
                    buf.readVarInt(),
                    ItemStack.OPTIONAL_LIST_STREAM_CODEC.decode(buf),
                    buf.readVarLong()
            )
    );

    public static GiftBoxEventPayload purchased(int tier) {
        return new GiftBoxEventPayload(false, tier, 0, List.of(), 0L);
    }

    public static GiftBoxEventPayload opened(int tier, int quality, List<ItemStack> rewards, long totalValue) {
        return new GiftBoxEventPayload(true, tier, quality, List.copyOf(rewards), totalValue);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return ID;
    }
}
