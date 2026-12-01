package com.vcoins;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.inventory.MenuType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

public class VCoinsMod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("vcoins");
    public static final String MOD_ID = "vcoins";
    public static final MenuType<VGiftBoxMenu> VGIFT_MENU = Registry.register(
            BuiltInRegistries.MENU, Identifier.fromNamespaceAndPath(MOD_ID, "gift_box"),
            new MenuType<>(VGiftBoxMenu::new, net.minecraft.world.flag.FeatureFlags.VANILLA_SET));
    public static final MenuType<VFortunaMenu> VFORTUNA_MENU = Registry.register(
            BuiltInRegistries.MENU, Identifier.fromNamespaceAndPath(MOD_ID, "fortuna"),
            new MenuType<>(VFortunaMenu::new, net.minecraft.world.flag.FeatureFlags.VANILLA_SET));

    public static final MenuType<VTradeScreenHandler> VTRADE_SCREEN_HANDLER = Registry.register(
            BuiltInRegistries.MENU, Identifier.fromNamespaceAndPath(MOD_ID, "vtrade"),
            new MenuType<>(VTradeScreenHandler::new, net.minecraft.world.flag.FeatureFlags.VANILLA_SET)
    );
    public static final MenuType<VDuplicateScreenHandler> VDUPLICATE_SCREEN_HANDLER = Registry.register(
            BuiltInRegistries.MENU, Identifier.fromNamespaceAndPath(MOD_ID, "vduplicate"),
            new MenuType<>(VDuplicateScreenHandler::new, net.minecraft.world.flag.FeatureFlags.VANILLA_SET)
    );
    public static final MenuType<VBlackMarketScreenHandler> VBLACK_MARKET_SCREEN_HANDLER = Registry.register(
            BuiltInRegistries.MENU, Identifier.fromNamespaceAndPath(MOD_ID, "vblack_market"),
            new MenuType<>(VBlackMarketScreenHandler::new, net.minecraft.world.flag.FeatureFlags.VANILLA_SET)
    );
    public static final MenuType<VPriceHistoryMenu> VPRICE_HISTORY_MENU = Registry.register(
            BuiltInRegistries.MENU, Identifier.fromNamespaceAndPath(MOD_ID, "price_history"),
            new MenuType<>(VPriceHistoryMenu::new, net.minecraft.world.flag.FeatureFlags.VANILLA_SET)
    );

    @Override
    public void onInitialize() {
        VGiftBox.registerLifecycle();
        LOGGER.info("Initializing Veloria: Trading & Creation...");

        registerActionNetworking();
        registerMenuNetworking();

        // Register Payloads
        PayloadTypeRegistry.clientboundPlay().register(VCoinsSyncPayload.ID, VCoinsSyncPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(BlackMarketSyncPayload.ID, BlackMarketSyncPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MarketSyncPayload.ID, MarketSyncPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(PriceHistoryPayload.ID, PriceHistoryPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(GiftBoxEventPayload.ID, GiftBoxEventPayload.CODEC);

        // Hover price chart: clients pull one item's history on demand (rate-limited, off-tick).
        PayloadTypeRegistry.serverboundPlay().register(PriceHistoryRequestPayload.ID, PriceHistoryRequestPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(PriceHistoryRequestPayload.ID, (payload, context) ->
                context.server().execute(() ->
                        VMarketHistory.handleRequest(context.server(), context.player(), payload.key())));
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                VMarketHistory.forgetPlayer(handler.getPlayer().getUUID()));

        // Register commands
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            VCoinsCommands.register(dispatcher);
            BlackMarketAdminCommands.register(dispatcher);
        });

        // Initialize Pricing Engine on server start or on demand
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            VCoinsPricing.ensureInitialized();
            VCoinsPricing.calculateRecipes(server);
            VMarketEngine.load(server);
            VMarketSimulator.start(server); // Ghost market — 120 000 phantom traders + price history sampler
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            VMarketSimulator.stop();
            VMarketEngine.saveAndFlush(server);
        });

        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(server -> {
            // Reconcile live quotes every second; trades also push immediate updates.
            if (server.getTickCount() % 20 == 0) {
                VMarketEngine.tick(server);
            }
        });
        
        VCoinsState.registerEvents();
        VBlackMarket.registerEvents();
        VFortuna.register();
    }

    private static void registerActionNetworking() {
        PayloadTypeRegistry.serverboundPlay().register(ShopActionPayload.ID, ShopActionPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ShopTransactionPayload.ID, ShopTransactionPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(BlackMarketBuyPayload.ID, BlackMarketBuyPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(BlackMarketRevealPayload.ID, BlackMarketRevealPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(BlackMarketResetActionPayload.ID, BlackMarketResetActionPayload.CODEC);
        
        ServerPlayNetworking.registerGlobalReceiver(ShopActionPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                if (context.player().containerMenu instanceof VTradeScreenHandler shop) {
                    handleShopAction(shop, context.player(), payload.action(), payload.data());
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(ShopTransactionPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                if (context.player().containerMenu instanceof VTradeScreenHandler shop) {
                    shop.handleTransaction(context.player(), payload.slotIndex(), payload.buyStack());
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(BlackMarketBuyPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                VBlackMarket.buyItem(context.player(), payload.slotIndex(), payload.buyStack());
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(BlackMarketRevealPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                if (!(context.player().containerMenu instanceof VBlackMarketScreenHandler)) return;
                if (payload.slotIndex() < -1 || payload.slotIndex() >= VBlackMarket.DAILY_ITEM_COUNT) return;
                VBlackMarket.revealCard(context.player().getUUID(), payload.slotIndex());
                if (context.server() != null) {
                    VBlackMarket.save(context.server());
                }
                VBlackMarket.syncToPlayer(context.player());
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(BlackMarketResetActionPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                VBlackMarket.useBankedReset(context.player());
            });
        });
    }

    private static void handleShopAction(VTradeScreenHandler shop, ServerPlayer player, String action, String data) {
        if ("FORTUNA".equals(action)) { VFortuna.open(player); return; }
        if ("GIFTBOX".equals(action)) { VGiftBox.showMenu(player); return; }
        if ("PRICE_HISTORY".equals(action)) {
            player.openMenu(new net.minecraft.world.SimpleMenuProvider(
                    (syncId, inv, p) -> new VPriceHistoryMenu(syncId, inv),
                    Component.translatable("vcoins.history.title")));
            syncCoins(player);
            VMarketEngine.syncToPlayer(player);
            return;
        }
        if ("SCROLL".equals(action)) {
            try {
                shop.setScrollOffset(Integer.parseInt(data));
                shop.broadcastChanges();
            } catch (Exception ignored) {}
        } else if ("TAB".equals(action)) {
            try {
                shop.setCategory(ShopCategory.valueOf(data));
                shop.broadcastChanges();
            } catch (Exception ignored) {}
        } else if ("SEARCH".equals(action)) {
            shop.setSearchQuery(data);
            shop.broadcastChanges();
        } else if ("SELL_ALL".equals(action)) {
            shop.sellAll();
        } else if ("SWIPE_SELL".equals(action)) {
            try {
                shop.handleSwipeSellSlot(player, Integer.parseInt(data));
            } catch (Exception ignored) {}
        } else if ("SELL_ONE_SLOT".equals(action)) {
            try {
                shop.handleSellOneFromSlot(player, Integer.parseInt(data));
            } catch (Exception ignored) {}
        } else if ("SELL_ONE_SHOP".equals(action)) {
            try {
                shop.handleSellOneMatchingShopSlot(player, Integer.parseInt(data));
            } catch (Exception ignored) {}
        } else if ("BUY_ONE_INV".equals(action)) {
            try {
                shop.handleBuyOneMatchingInventorySlot(player, Integer.parseInt(data));
            } catch (Exception ignored) {}
        } else if ("SELL_MATCHING_SLOT".equals(action)) {
            try {
                shop.handleSellMatchingSlot(player, Integer.parseInt(data));
            } catch (Exception ignored) {}
        } else if ("SELL_LAST_MATCHING".equals(action)) {
            shop.handleSellLastMatching(player);
        } else if ("DUPLICATE".equals(action)) {
            try {
                int slotIndex = Integer.parseInt(data);
                shop.handleDuplicate(player, slotIndex);
            } catch (Exception ignored) {}
        }
    }

    private static void registerMenuNetworking() {
        PayloadTypeRegistry.serverboundPlay().register(OpenShopPayload.ID, OpenShopPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(OpenShopPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                ServerPlayer p = context.player();
                if (!p.isAlive() || p.isRemoved() || p.isCreative() || p.isSpectator()) {
                    p.sendOverlayMessage(Component.translatable("vcoins.message.cannot_trade").withStyle(net.minecraft.ChatFormatting.RED));
                    return;
                }
                p.openMenu(new net.minecraft.world.SimpleMenuProvider(
                        (syncId, inv, pl) -> new VTradeScreenHandler(syncId, inv),
                        Component.translatable("vcoins.title")
                ));
                p.playSound(SoundEvents.CHEST_OPEN, 0.65f, 1.1f);
                syncCoins(p);
                VMarketEngine.syncToPlayer(p);
            });
        });

        PayloadTypeRegistry.serverboundPlay().register(DuplicateActionPayload.ID, DuplicateActionPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(DuplicateActionPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                if (context.player().containerMenu instanceof VDuplicateScreenHandler duplicateMenu) {
                    duplicateMenu.handleDuplicate(context.player(), payload.slotIndex());
                }
            });
        });

        PayloadTypeRegistry.serverboundPlay().register(OpenDuplicatePayload.ID, OpenDuplicatePayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(OpenDuplicatePayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                ServerPlayer p = context.player();
                if (!p.isAlive() || p.isRemoved() || p.isCreative() || p.isSpectator()) {
                    p.sendOverlayMessage(Component.translatable("vcoins.message.cannot_trade").withStyle(net.minecraft.ChatFormatting.RED));
                    return;
                }
                p.openMenu(new net.minecraft.world.SimpleMenuProvider(
                        (syncId, inv, player) -> new VDuplicateScreenHandler(syncId, inv),
                        Component.translatable("vcoins.duplicate.title")
                ));
                p.playSound(SoundEvents.ANVIL_USE, 0.4f, 1.2f);
                syncCoins(p);
            });
        });

        PayloadTypeRegistry.serverboundPlay().register(OpenBlackMarketPayload.ID, OpenBlackMarketPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(OpenBlackMarketPayload.ID, (payload, context) -> {
            context.server().execute(() -> {
                ServerPlayer p = context.player();
                if (!p.isAlive() || p.isRemoved() || p.isCreative() || p.isSpectator()) {
                    p.sendOverlayMessage(Component.translatable("vcoins.message.cannot_trade").withStyle(net.minecraft.ChatFormatting.RED));
                    return;
                }
                p.openMenu(new net.minecraft.world.SimpleMenuProvider(
                        (syncId, inv, player) -> new VBlackMarketScreenHandler(syncId, inv),
                        Component.translatable("vcoins.black_market.title")
                ));
                p.playSound(SoundEvents.PORTAL_TRAVEL, 0.35f, 1.8f);
                p.playSound(SoundEvents.CHEST_OPEN, 0.65f, 1.2f);
                syncCoins(p);
                VBlackMarket.syncToPlayer(p);
            });
        });
    }

    public static void syncCoins(ServerPlayer player) {
        long coins = VCoinsState.getCoins(player.getUUID());
        ServerPlayNetworking.send(player, new VCoinsSyncPayload(coins));
    }
}
