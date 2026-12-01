package com.vcoins;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

public class VCoinsClientMod implements ClientModInitializer {
    private static final KeyMapping.Category VTRADING_CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath(VCoinsMod.MOD_ID, "main")
    );

    @Override
    public void onInitializeClient() {
        VCoinsMod.LOGGER.info("Initializing Veloria client...");
        
        VMarketEngine.registerClientThread();
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            VMarketEngine.clearClientSync();
            VCoinsState.clearClientCoins();
            VBlackMarketScreen.clearClientSync();
            PriceHistoryClient.clear();
        });
        registerScreens();
        registerKeybindings();
        registerNetworking();
        registerTooltips();
    }

    private static void registerScreens() {
        net.minecraft.client.gui.screens.MenuScreens.register(VCoinsMod.VGIFT_MENU, VGiftBoxScreen::new);
        net.minecraft.client.gui.screens.MenuScreens.register(VCoinsMod.VFORTUNA_MENU, VFortunaScreen::new);
        net.minecraft.client.gui.screens.MenuScreens.register(VCoinsMod.VTRADE_SCREEN_HANDLER, VTradeScreen::new);
        net.minecraft.client.gui.screens.MenuScreens.register(VCoinsMod.VDUPLICATE_SCREEN_HANDLER, VDuplicateScreen::new);
        net.minecraft.client.gui.screens.MenuScreens.register(VCoinsMod.VBLACK_MARKET_SCREEN_HANDLER, VBlackMarketScreen::new);
        net.minecraft.client.gui.screens.MenuScreens.register(VCoinsMod.VPRICE_HISTORY_MENU, VPriceHistoryScreen::new);
    }

    private static void registerKeybindings() {
        KeyMapping openShopKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.vcoins.open_shop", 
            InputConstants.Type.KEYBOARD, 
            InputConstants.KEY_B, 
            VTRADING_CATEGORY
        ));

        KeyMapping motionKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.vcoins.reduced_motion", InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), VTRADING_CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (motionKey.consumeClick()) {
                boolean reduced = VCoinsPurchaseConfirm.toggleReducedMotion();
                if (client.player != null) client.player.sendOverlayMessage(net.minecraft.network.chat.Component.translatable(
                        reduced ? "vcoins.motion.reduced" : "vcoins.motion.full"));
            }
            while (openShopKey.consumeClick()) {
                ClientPlayNetworking.send(new OpenShopPayload());
            }
        });
    }

    private static void registerNetworking() {
        ClientPlayNetworking.registerGlobalReceiver(VCoinsSyncPayload.ID, (payload, context) -> {
            context.client().execute(() -> {
                if (context.client().player != null) {
                    VeloriaMenuEffects.balanceChanged(VCoinsState.getClientCoins(context.client().player.getUUID()), payload.coins());
                    VCoinsState.setClientCoins(context.client().player.getUUID(), payload.coins());
                }
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(BlackMarketSyncPayload.ID, (payload, context) -> {
            context.client().execute(() -> {
                VBlackMarketScreen.handleSyncPayload(payload);
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(MarketSyncPayload.ID, (payload, context) -> {
            context.client().execute(() -> {
                VMarketEngine.applyClientSync(payload.serverEpochSecond(), payload.volumes());
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(PriceHistoryPayload.ID, (payload, context) ->
                context.client().execute(() -> PriceHistoryClient.accept(payload)));

        ClientPlayNetworking.registerGlobalReceiver(GiftBoxEventPayload.ID, (payload, context) ->
                context.client().execute(() -> {
                    var client = context.client();
                    if (client.gui != null && client.gui.screen() instanceof VGiftBoxScreen giftScreen) {
                        giftScreen.handleGiftEvent(payload);
                    } else if (payload.opened() && client.gui != null && client.gui.screen() == null) {
                        client.setScreenAndShow(new VGiftBoxRevealScreen(payload));
                    }
                }));
    }

    private static void registerTooltips() {
        net.fabricmc.fabric.api.client.rendering.v1.ClientTooltipComponentCallback.EVENT.register(data ->
                data instanceof PriceChartTooltip chart ? new PriceChartTooltip.Renderer(chart) : null);
        net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback.EVENT.register((stack, tooltipContext, tooltipType, lines) -> {
            VeloriaTooltip.removeDebugLines(lines, stack);
            if (VBlackMarket.isRomanGodItem(stack)) {
                // Legacy Mythic items baked "Free" into their lore; show the stored valuation instead.
                long relicPrice = VBlackMarket.getRomanGodItemPrice(stack);
                if (relicPrice > 0) {
                    lines.replaceAll(line -> line.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents text
                            && text.getKey().equals("vcoins.black_market.free_claim")
                            ? VBlackMarket.blackMarketValuationLine(relicPrice) : line);
                }
                // Keep the vanilla title component intact: anvil names can contain nested styles.
                // Only wrap the lore; flattening the title loses colors and obfuscated text.
                var font = net.minecraft.client.Minecraft.getInstance().font;
                for (int i = 1; i < lines.size(); i++) {
                    var line = lines.get(i);
                    String text = line.getString();
                    if (font.width(text) <= 280) continue;
                    var wrapped = new java.util.ArrayList<net.minecraft.network.chat.Component>();
                    while (!text.isEmpty()) {
                        String part = font.plainSubstrByWidth(text, 280);
                        if (part.isEmpty()) break;
                        if (part.length() < text.length() && part.lastIndexOf(' ') > 0) part = part.substring(0, part.lastIndexOf(' '));
                        wrapped.add(net.minecraft.network.chat.Component.literal(part).withStyle(line.getStyle()));
                        text = text.substring(part.length()).stripLeading();
                    }
                    lines.remove(i);
                    lines.addAll(i, wrapped);
                    i += wrapped.size() - 1;
                }
                return;
            }
            long sellPrice = VCoinsPricing.getSellPrice(stack);
            long buyPrice = VCoinsPricing.getPrice(stack);

            if (buyPrice <= 0 && sellPrice <= 0) {
                return;
            }

            for (net.minecraft.network.chat.Component line : lines) {
                if (line.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents text
                        && (text.getKey().equals("vcoins.tooltip.buy_price")
                        || text.getKey().equals("vcoins.tooltip.sell_price"))) {
                    return;
                }
            }

            VMarketEngine.MarketTrend trend = VMarketEngine.getTrend(stack);

            lines.add(net.minecraft.network.chat.Component.empty());
            if (buyPrice > 0) {
                net.minecraft.network.chat.MutableComponent buyComp = net.minecraft.network.chat.Component.translatable(
                        "vcoins.tooltip.buy_price", String.format(java.util.Locale.ROOT, "%,d", buyPrice))
                        .withStyle(net.minecraft.ChatFormatting.YELLOW);
                buyComp.append(net.minecraft.network.chat.Component.literal(" ")).append(trend.getBadge());
                lines.add(buyComp);
            }
            if (sellPrice > 0) {
                net.minecraft.network.chat.MutableComponent sellComp = net.minecraft.network.chat.Component.translatable(
                        "vcoins.tooltip.sell_price", String.format(java.util.Locale.ROOT, "%,d", sellPrice))
                        .withStyle(net.minecraft.ChatFormatting.GREEN);
                sellComp.append(net.minecraft.network.chat.Component.literal(" ")).append(VMarketEngine.getSellTrend(stack).getBadge());
                lines.add(sellComp);
                if (VCoinsPricing.getEnchantmentCount(stack) > 0) {
                    lines.add(net.minecraft.network.chat.Component.translatable("vcoins.tooltip.resale_material_only")
                            .withStyle(net.minecraft.ChatFormatting.DARK_GRAY));
                }
            }
        });
    }
}
