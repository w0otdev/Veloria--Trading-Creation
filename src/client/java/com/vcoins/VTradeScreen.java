package com.vcoins;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class VTradeScreen extends VeloriaContainerScreen<VTradeScreenHandler> {
    private final VeloriaMerchantPreview merchantPreview = new VeloriaMerchantPreview();
    private final VCoinsPurchaseConfirm purchaseConfirm = new VCoinsPurchaseConfirm();
    private static final int TAB_WIDTH = 27;
    private static final int TAB_HEIGHT = 28;
    private static final int TAB_GAP = 1;
    private static final int TOP_TAB_COUNT = 7;
    private static final int SCROLLBAR_X = 194;
    private static final int SCROLLBAR_Y = 38;
    private static final int SCROLLBAR_HEIGHT = 90;
    private static final int SCROLL_THUMB_HEIGHT = 15;
    private static final int SHOP_X = VTradeScreenHandler.SHOP_X;
    private static final int SHOP_Y = VTradeScreenHandler.SHOP_Y;
    private static final int PLAYER_X = VTradeScreenHandler.PLAYER_X;
    private static final int PLAYER_INVENTORY_Y = VTradeScreenHandler.PLAYER_INVENTORY_Y;
    private static final int PLAYER_HOTBAR_Y = VTradeScreenHandler.PLAYER_HOTBAR_Y;
    private static final int SLOT_SPACING = 18;
    private static final int SLOT_SIZE = 16;
    private static final long HOLD_BUY_DELAY_MS = 380L;
    private static final long HOLD_BUY_INTERVAL_MS = 110L;
    private static final long DOUBLE_CLICK_MS = 340L;
    private static final long WHEEL_TRADE_COOLDOWN_MS = 45L;
    private static final int MOUSE_BUTTON_BACK = 3;
    private static final int MOUSE_BUTTON_FORWARD = 4;

    private static final ShopCategory[] TABS = {
            ShopCategory.ALL,
            ShopCategory.BUILDING,
            ShopCategory.COLORED,
            ShopCategory.NATURAL,
            ShopCategory.FUNCTIONAL,
            ShopCategory.REDSTONE,
            ShopCategory.TOOLS,
            ShopCategory.COMBAT,
            ShopCategory.FOOD,
            ShopCategory.INGREDIENTS,
            ShopCategory.MISC,
            ShopCategory.BUYBACK
    };

    private static final Component TITLE_LABEL = Component.translatable("vcoins.title");
    private static final Component INVENTORY_LABEL = Component.translatable("vcoins.inventory");

    private EditBox searchBox;
    private String searchText = "";
    private ItemStack[] tabIconStacks;
    private ShopCategory selectedCategory = ShopCategory.ALL;
    private float scrollPosition;
    private boolean scrolling;
    private int lastScrollOffset = 0;
    private int lastSyncedViewRevision = 0;
    private int lastSyncedMaxRows = -1;
    private int pendingViewSyncs = 0;
    private long pendingViewSyncSinceMs = 0L;

    // View Navigation Buttons
    private Button verifyToggleButton;
    private Button blackMarketTabButton;
    private Button duplicateTabButton;
    private Button priceHistoryButton;
    private ItemStack lastHoveredTradeable = ItemStack.EMPTY;

    // Mouse gesture state
    private boolean swipeSelling = false;
    private final java.util.Set<Integer> swipeSoldSlots = new java.util.HashSet<>();
    private final java.util.Map<Integer, Long> swipeFlashUntil = new java.util.HashMap<>();
    private int lastShiftClickSlot = -1;
    private long lastShiftClickMs = 0L;
    private int holdBuySlot = -1;
    private boolean holdBuyStack = false;
    private long holdBuyStartMs = 0L;
    private long holdBuyLastRepeatMs = 0L;
    private long lastWheelTradeMs = 0L;
    private double lastMouseX = -1.0;
    private double lastMouseY = -1.0;

    public VTradeScreen(VTradeScreenHandler handler, Inventory inventory, Component title) {
        super(handler, inventory, title, 236, 250);
        this.inventoryLabelX = 1000;
        this.titleLabelX = 1000;
    }

    @Override
    protected void init() {
        super.init();
        this.tabIconStacks = new ItemStack[TABS.length];
        for (int i = 0; i < TABS.length; i++) {
            this.tabIconStacks[i] = new ItemStack(getTabIcon(TABS[i]));
        }

        if (this.searchBox != null) {
            this.searchText = this.searchBox.getValue();
        }
        this.searchBox = new EditBox(this.font, this.leftPos + 112, this.topPos + 6, 110, 15,
                Component.translatable("vcoins.search"));
        this.searchBox.setMaxLength(50);
        this.searchBox.setHint(Component.translatable("vcoins.search"));
        if (!this.searchText.isEmpty()) {
            this.searchBox.setValue(this.searchText);
        }
        this.searchBox.setResponder(this::onSearchChanged);
        this.addRenderableWidget(this.searchBox);

        // Công tắc bật/tắt xác minh giao dịch >100k
        this.verifyToggleButton = this.addRenderableWidget(VeloriaButton.create(
                VCoinsPurchaseConfirm.getToggleLabel(),
                button -> {
                    boolean enabled = VCoinsPurchaseConfirm.toggleConfirmation();
                    updateVerifyToggleButton();
                    if (this.minecraft != null) {
                        this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), enabled ? 1.15f : 0.85f));
                        if (this.minecraft.player != null) {
                            this.minecraft.player.sendOverlayMessage(
                                    Component.translatable(enabled ? "vcoins.verify.msg_on" : "vcoins.verify.msg_off")
                                            .withStyle(enabled ? ChatFormatting.GREEN : ChatFormatting.GOLD)
                            );
                        }
                    }
                })
                .bounds(this.leftPos + 198, this.topPos + PLAYER_INVENTORY_Y + 24, 18, 18)
                .icon(VeloriaButton.Icon.VERIFY)
                .tooltip(VCoinsPurchaseConfirm.getToggleTooltip())
                .build());

        // Main destinations share one row; utility actions sit to the right of the inventory.
        this.blackMarketTabButton = this.addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.tab.black_market"),
                button -> {
                    if (this.minecraft != null) {
                        this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), 1.0f));
                    }
                    ClientPlayNetworking.send(new OpenBlackMarketPayload());
                })
                .bounds(this.leftPos + 14, this.topPos + 132, 78, 16)
                .build());

        this.addRenderableWidget(VeloriaButton.create(Component.literal("Fortuna"),
                button -> ClientPlayNetworking.send(new ShopActionPayload("FORTUNA", "")))
                .bounds(this.leftPos + 95, this.topPos + 132, 62, 16).build());

        this.addRenderableWidget(VeloriaButton.create(Component.literal("Gift Box"),
                button -> ClientPlayNetworking.send(new ShopActionPayload("GIFTBOX", "")))
                .bounds(this.leftPos + 160, this.topPos + 132, 62, 16).build());

        this.duplicateTabButton = this.addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.duplicate.open"),
                button -> {
                    if (this.minecraft != null) {
                        this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), 1.0f));
                    }
                    ClientPlayNetworking.send(new OpenDuplicatePayload());
                })
                .bounds(this.leftPos + 198, this.topPos + PLAYER_INVENTORY_Y + 2, 18, 18)
                .icon(VeloriaButton.Icon.DUPLICATE)
                .tooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("vcoins.duplicate.open")))
                .build());

        this.priceHistoryButton = this.addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.history.open"),
                button -> {
                    if (this.minecraft != null) {
                        this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), 1.0f));
                    }
                    VPriceHistoryScreen.setInitialItem(this.lastHoveredTradeable);
                    ClientPlayNetworking.send(new ShopActionPayload("PRICE_HISTORY", ""));
                })
                .bounds(this.leftPos + 198, this.topPos + PLAYER_INVENTORY_Y + 46, 18, 18)
                .icon(VeloriaButton.Icon.CHART)
                .tooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("vcoins.history.open_tooltip")))
                .build());

        this.setInitialFocus(this.searchBox);
    }

    private void updateVerifyToggleButton() {
        if (this.verifyToggleButton != null) {
            this.verifyToggleButton.setMessage(VCoinsPurchaseConfirm.getToggleLabel());
            this.verifyToggleButton.setTooltip(VCoinsPurchaseConfirm.getToggleTooltip());
        }
    }

    @Override
    public void removed() {
        this.holdBuySlot = -1;
        this.swipeSelling = false;
        this.swipeSoldSlots.clear();
        super.removed();
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        syncScrollStateFromMenu();
        tickHoldBuy();
    }

    private void tickHoldBuy() {
        if (this.holdBuySlot < 0) return;
        if (this.selectedCategory == ShopCategory.BUYBACK
                || !this.menu.getCarried().isEmpty()
                || getShopSlotAt(this.lastMouseX, this.lastMouseY) != this.holdBuySlot) {
            this.holdBuySlot = -1;
            return;
        }
        long now = System.currentTimeMillis();
        if (now - this.holdBuyStartMs < HOLD_BUY_DELAY_MS
                || now - this.holdBuyLastRepeatMs < HOLD_BUY_INTERVAL_MS) {
            return;
        }
        Slot slot = this.menu.slots.get(this.holdBuySlot);
        if (slot == null || !slot.hasItem()) {
            this.holdBuySlot = -1;
            return;
        }
        ItemStack stack = slot.getItem();
        long unitPrice = VCoinsPricing.getPrice(stack);
        int amount = this.holdBuyStack ? stack.getMaxStackSize() : 1;
        long totalCost = safeMultiply(unitPrice, amount);
        long balance = (this.minecraft != null && this.minecraft.player != null)
                ? VCoinsState.getClientCoins(this.minecraft.player.getUUID()) : 0L;
        if (unitPrice <= 0L || balance < totalCost) {
            this.holdBuySlot = -1;
            return;
        }
        if (purchaseConfirm.checkOrArm(this.holdBuySlot, this.holdBuyStack, stack, totalCost, this.minecraft)) {
            ClientPlayNetworking.send(new ShopTransactionPayload(this.holdBuySlot, this.holdBuyStack));
            this.holdBuyLastRepeatMs = now;
        } else {
            // Waiting for >100k confirmation; pause auto-repeat until confirmed.
            this.holdBuySlot = -1;
        }
    }

    private void syncScrollStateFromMenu() {
        int maxRows = this.menu.getMaxRows();
        int revision = this.menu.getViewRevision();
        int serverOffset = this.menu.getScrollOffset();

        if (revision != this.lastSyncedViewRevision) {
            int delta = (revision - this.lastSyncedViewRevision) & 0x7FFF;
            this.lastSyncedViewRevision = revision;
            this.pendingViewSyncs = Math.max(0, this.pendingViewSyncs - delta);
            this.lastSyncedMaxRows = maxRows;
            this.lastScrollOffset = serverOffset;
            this.scrollPosition = maxRows > 0 ? Math.clamp((float) serverOffset / maxRows, 0.0f, 1.0f) : 0.0f;
            if (maxRows <= 0) {
                this.scrolling = false;
            }
            return;
        }

        if (this.pendingViewSyncs > 0 && System.currentTimeMillis() - this.pendingViewSyncSinceMs > 1000L) {
            this.pendingViewSyncs = 0;
        }

        if (maxRows != this.lastSyncedMaxRows) {
            this.lastSyncedMaxRows = maxRows;
            if (maxRows <= 0) {
                this.scrollPosition = 0.0f;
                this.lastScrollOffset = 0;
                this.scrolling = false;
            } else if (!this.scrolling || this.lastScrollOffset > maxRows) {
                this.lastScrollOffset = serverOffset;
                this.scrollPosition = Math.clamp((float) serverOffset / maxRows, 0.0f, 1.0f);
            }
        } else if (maxRows <= 0) {
            this.scrollPosition = 0.0f;
            this.lastScrollOffset = 0;
            this.scrolling = false;
        }
    }

    private void onSearchChanged(String query) {
        this.searchText = query;
        this.scrollPosition = 0.0f;
        this.scrolling = false;
        this.lastScrollOffset = 0;
        this.pendingViewSyncs++;
        this.pendingViewSyncSinceMs = System.currentTimeMillis();
        this.purchaseConfirm.reset();
        ClientPlayNetworking.send(new ShopActionPayload("SEARCH", query));
    }

    private void selectCategory(ShopCategory category) {
        if (this.selectedCategory == category) return;
        this.selectedCategory = category;
        this.scrollPosition = 0.0f;
        this.scrolling = false;
        this.lastScrollOffset = 0;
        this.pendingViewSyncs++;
        this.pendingViewSyncSinceMs = System.currentTimeMillis();
        this.purchaseConfirm.reset();
        VeloriaMenuEffects.categoryChanged();
        if (this.minecraft != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), 1.0f));
        }
        ClientPlayNetworking.send(new ShopActionPayload("TAB", category.name()));
    }

    private void clearSearchFocus() {
        if (this.getFocused() == this.searchBox) {
            this.setFocused(null);
        } else if (this.searchBox != null && this.searchBox.isFocused()) {
            this.searchBox.setFocused(false);
        }
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor extractor, int mouseX, int mouseY, float delta) {
        this.lastMouseX = mouseX;
        this.lastMouseY = mouseY;
        tickHoldBuy();
        super.extractBackground(extractor, mouseX, mouseY, delta);
        merchantPreview.drawBehindMenu(extractor, this.leftPos, this.topPos, this.height, mouseX, mouseY);
        drawPanel(extractor);

        drawTabs(extractor);
        drawSlotGrid(extractor, SHOP_X, SHOP_Y, VTradeScreenHandler.SHOP_COLUMNS, VTradeScreenHandler.SHOP_ROWS);
        drawScrollbar(extractor);

        if (purchaseConfirm.isArmed()) {
            purchaseConfirm.renderBanner(extractor, this.font, this.leftPos + 16, this.topPos + 22, 204, 13);
        } else {
            renderShopBalance(extractor);
        }

        // Shared player inventory grid
        drawSlotGrid(extractor, PLAYER_X, PLAYER_INVENTORY_Y, 9, 3);
        drawSlotGrid(extractor, PLAYER_X, PLAYER_HOTBAR_Y, 9, 1);

        // Toolbar decorative tray
        extractor.fill(this.leftPos + 12, this.topPos + 130, this.leftPos + 224, this.topPos + 150, 0x55080310);
        extractor.fill(this.leftPos + 12, this.topPos + 130, this.leftPos + 224, this.topPos + 131, 0x22D4AF37);
        extractor.fill(this.leftPos + 12, this.topPos + 149, this.leftPos + 224, this.topPos + 150, 0x22D4AF37);

        // Player Inventory label
        extractor.text(this.font, INVENTORY_LABEL,
                this.leftPos + PLAYER_X, this.topPos + 153, 0xFFC8A96E, false);
        VeloriaMenuEffects.draw(extractor, this.leftPos, this.topPos, this.imageWidth, this.imageHeight);
    }

    private void renderShopBalance(GuiGraphicsExtractor extractor) {
        long balance = this.minecraft != null && this.minecraft.player != null
                ? VCoinsState.getClientCoins(this.minecraft.player.getUUID())
                : 0L;
        extractor.fill(this.leftPos + 16, this.topPos + 22, this.leftPos + 220, this.topPos + 35, 0x88080310);
        extractor.fill(this.leftPos + 16, this.topPos + 22, this.leftPos + 220, this.topPos + 23, 0x33D4AF37);
        extractor.fill(this.leftPos + 16, this.topPos + 34, this.leftPos + 220, this.topPos + 35, 0x33D4AF37);
        extractor.text(this.font, Component.translatable("vcoins.balance", formatNumber(balance)),
                this.leftPos + 20, this.topPos + 24, 0xFFE8B829, true);
    }

    @Override
    protected void extractSlot(GuiGraphicsExtractor extractor, Slot slot, int mouseX, int mouseY) {
        super.extractSlot(extractor, slot, mouseX, mouseY);

        if (slot.index < VTradeScreenHandler.SHOP_SLOT_COUNT && slot.hasItem()
                && selectedCategory != ShopCategory.BUYBACK) {
            var trend = VMarketEngine.getTrend(slot.getItem());
            extractor.text(this.font, trend.getArrowComponent(),
                    slot.x + 11, slot.y, 0xFFFFFFFF, true);
        }
        if (slot.index < VTradeScreenHandler.SHOP_SLOT_COUNT && slot.hasItem() && purchaseConfirm.isSlotPending(slot.index)) {
            purchaseConfirm.renderSlotWarningPulse(extractor, slot.x - 1, slot.y - 1, 18);
        }
        if (slot.index == this.holdBuySlot && System.currentTimeMillis() - this.holdBuyStartMs >= 160L) {
            InventoryTextures.frame(extractor, slot.x - 1, slot.y - 1, 18, 18, 0xFFFFD36B);
        }
        Long flashUntil = this.swipeFlashUntil.get(slot.index);
        if (flashUntil != null) {
            long remaining = flashUntil - System.currentTimeMillis();
            if (remaining > 0L) {
                int alpha = (int) Math.clamp((remaining / 240.0) * 140.0, 20.0, 140.0);
                extractor.fill(slot.x, slot.y, slot.x + 16, slot.y + 16, (alpha << 24) | 0x55E07A);
                InventoryTextures.frame(extractor, slot.x - 1, slot.y - 1, 18, 18, 0xCC55E07A);
            } else {
                this.swipeFlashUntil.remove(slot.index);
            }
        }
    }

    private void drawPanel(GuiGraphicsExtractor extractor) {
        InventoryTextures.panel(extractor, this.leftPos, this.topPos, this.imageWidth, this.imageHeight);
        extractor.text(this.font, TITLE_LABEL, this.leftPos + 18, this.topPos + 9, 0xFFD4AF37, false);
    }

    private void drawSlotGrid(GuiGraphicsExtractor extractor, int relativeX, int relativeY, int columns, int rows) {
        InventoryTextures.slots(extractor, this.leftPos + relativeX, this.topPos + relativeY, columns, rows);
    }

    private void drawTabs(GuiGraphicsExtractor extractor) {
        for (int index = 0; index < TABS.length; index++) {
            TabBounds bounds = getTabBounds(index);
            boolean selected = TABS[index] == this.selectedCategory;
            InventoryTextures.button(extractor, bounds.x(), bounds.y(), bounds.width(), bounds.height(),
                    true, selected, selected ? 0.65f : 0f);
            if (selected) {
                if (index < TOP_TAB_COUNT) {
                    extractor.fill(bounds.x() + 2, bounds.y() + bounds.height() - 2, bounds.x() + bounds.width() - 2, bounds.y() + bounds.height(), 0xFFD4AF37);
                } else {
                    extractor.fill(bounds.x() + 2, bounds.y(), bounds.x() + bounds.width() - 2, bounds.y() + 2, 0xFFD4AF37);
                }
            }
            extractor.item(this.tabIconStacks[index], bounds.x() + 5, bounds.y() + 6);
        }
    }

    private void drawScrollbar(GuiGraphicsExtractor extractor) {
        syncScrollStateFromMenu();
        int trackX = this.leftPos + SCROLLBAR_X;
        int trackY = this.topPos + SCROLLBAR_Y;
        int maxRows = this.menu.getMaxRows();
        boolean enabled = maxRows > 0;

        InventoryTextures.recess(extractor, trackX, trackY, 12, SCROLLBAR_HEIGHT);
        int travel = SCROLLBAR_HEIGHT - SCROLL_THUMB_HEIGHT;
        int thumbY = trackY + (enabled && this.pendingViewSyncs == 0 ? Math.round(this.scrollPosition * travel) : 0);
        InventoryTextures.scrollThumb(extractor, trackX, thumbY, 12, SCROLL_THUMB_HEIGHT, enabled);
    }

    @Override
    protected void extractLabels(GuiGraphicsExtractor extractor, int mouseX, int mouseY) {
    }

    @Override
    protected void extractTooltip(GuiGraphicsExtractor extractor, int mouseX, int mouseY) {
        if (this.hoveredSlot != null && this.hoveredSlot.hasItem()) {
            extractSlotTooltip(extractor, mouseX, mouseY);
            return;
        }

        for (int index = 0; index < TABS.length; index++) {
            TabBounds bounds = getTabBounds(index);
            if (bounds.contains(mouseX, mouseY)) {
                extractor.setTooltipForNextFrame(this.font, getTabName(TABS[index]), mouseX, mouseY);
                return;
            }
        }
    }

    private void extractSlotTooltip(GuiGraphicsExtractor extractor, int mouseX, int mouseY) {
        Slot slot = this.hoveredSlot;
        ItemStack stack = slot.getItem();
        var tooltip = new ArrayList<>(this.getTooltipFromContainerItem(stack));
        VeloriaTooltip.removeDebugLines(tooltip, stack);

        if (slot.index < VTradeScreenHandler.SHOP_SLOT_COUNT) {
            long buyPrice = (selectedCategory == ShopCategory.BUYBACK)
                    ? this.menu.getBuybackUnitPrice(slot.index)
                    : VCoinsPricing.getPrice(stack);
            long sellPrice = VCoinsPricing.getSellPrice(stack);

            if (selectedCategory != ShopCategory.BUYBACK) {
                var trend = VMarketEngine.getTrend(stack);
                if (trend.percentChange() != 0) {
                    tooltip.add(Component.empty());
                    tooltip.add(Component.literal("§7Xu hướng: ").append(trend.getBadge()));
                    if (!trend.reasonKey().isEmpty()) {
                        tooltip.add(Component.translatable(trend.reasonKey()).withStyle(ChatFormatting.DARK_GRAY, ChatFormatting.ITALIC));
                    }
                }
            }

            tooltip.add(Component.empty());
            if (buyPrice > 0) {
                tooltip.add(Component.translatable("vcoins.tooltip.buy_unit", formatNumber(buyPrice)).withStyle(ChatFormatting.YELLOW));
            }
            if (sellPrice > 0 && selectedCategory != ShopCategory.BUYBACK) {
                tooltip.add(Component.translatable("vcoins.tooltip.sell_unit", formatNumber(sellPrice)).withStyle(ChatFormatting.AQUA));
            }

            long balance = (this.minecraft != null && this.minecraft.player != null)
                    ? VCoinsState.getClientCoins(this.minecraft.player.getUUID()) : 0L;
            if (buyPrice > 0 && balance < buyPrice) {
                tooltip.add(Component.translatable("vcoins.tooltip.cannot_afford").withStyle(ChatFormatting.RED));
            } else if (buyPrice > 0) {
                tooltip.add((selectedCategory == ShopCategory.BUYBACK
                        ? Component.translatable("vcoins.tooltip.buyback_stack", stack.getCount())
                        : Component.translatable("vcoins.tooltip.buy_left")).withStyle(ChatFormatting.GRAY));
                if (stack.getMaxStackSize() > 1 && selectedCategory != ShopCategory.BUYBACK) {
                    tooltip.add(Component.translatable("vcoins.tooltip.buy_right_stack").withStyle(ChatFormatting.DARK_GRAY));
                }
                if (selectedCategory != ShopCategory.BUYBACK) {
                    tooltip.add(Component.translatable("vcoins.tooltip.gesture_shop").withStyle(ChatFormatting.DARK_GRAY));
                }
            }

            if (purchaseConfirm.isSlotPending(slot.index)) {
                tooltip.add(Component.empty());
                tooltip.add(Component.translatable("vcoins.verify.click_confirm").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
            }
        } else if (VCoinsPricing.getSellPrice(stack) > 0) {
            tooltip.add(Component.translatable("vcoins.tooltip.gesture_inv").withStyle(ChatFormatting.DARK_GRAY));
        }

        extractor.setTooltipForNextFrame(this.font, tooltip, withPriceChart(slot, stack), mouseX, mouseY,
                stack.get(net.minecraft.core.component.DataComponents.TOOLTIP_STYLE), true);
    }

    /**
     * Adds the hover price chart for shop and inventory items with a live market price. Only the
     * hovered item is ever requested; Ctrl switches between the 4-minute and 2-hour ranges.
     */
    private java.util.Optional<net.minecraft.world.inventory.tooltip.TooltipComponent> withPriceChart(Slot slot, ItemStack stack) {
        var image = stack.getTooltipImage();
        if (image.isPresent()) return image;
        boolean shopSlot = slot.index < VTradeScreenHandler.SHOP_SLOT_COUNT;
        if (shopSlot && selectedCategory == ShopCategory.BUYBACK) return image;
        long reference = VCoinsPricing.getReferencePrice(stack);
        if (reference <= 0L) return image;
        this.lastHoveredTradeable = stack.copyWithCount(1);
        String key = VCoinsPricing.getMarketKey(stack);
        boolean longRange = this.minecraft != null && this.minecraft.hasControlDown();
        return java.util.Optional.of(new PriceChartTooltip(PriceHistoryClient.poll(key), reference,
                VCoinsPricing.getPrice(stack), longRange));
    }

    @Override
    public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent click, boolean doubled) {
        double mouseX = click.x();
        double mouseY = click.y();
        this.lastMouseX = mouseX;
        this.lastMouseY = mouseY;

        // Right-click search box: instant clear & focus
        if (click.button() == InputConstants.MOUSE_BUTTON_RIGHT
                && this.searchBox != null && this.searchBox.isMouseOver(mouseX, mouseY)) {
            if (!this.searchBox.getValue().isEmpty()) {
                this.searchBox.setValue("");
            }
            this.setFocused(this.searchBox);
            if (this.minecraft != null) {
                this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), 1.15f));
            }
            return true;
        }

        // Mouse side buttons (Back / Forward): cycle category tabs
        if (click.button() == MOUSE_BUTTON_BACK) {
            clearSearchFocus();
            cycleCategory(-1);
            return true;
        }
        if (click.button() == MOUSE_BUTTON_FORWARD) {
            clearSearchFocus();
            cycleCategory(1);
            return true;
        }

        // Middle-click any tradeable item: jump straight to its Price History chart (never transacts)
        if (click.button() == InputConstants.MOUSE_BUTTON_MIDDLE) {
            int targetSlot = getShopSlotAt(mouseX, mouseY);
            if (targetSlot < 0) targetSlot = getPlayerSlotAt(mouseX, mouseY);
            if (targetSlot >= 0 && targetSlot < this.menu.slots.size()) {
                Slot slot = this.menu.slots.get(targetSlot);
                if (slot != null && slot.hasItem() && VCoinsPricing.getReferencePrice(slot.getItem()) > 0L) {
                    clearSearchFocus();
                    openPriceHistoryFor(slot.getItem());
                    return true;
                }
            }
        }

        if (click.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            for (int index = 0; index < TABS.length; index++) {
                TabBounds bounds = getTabBounds(index);
                if (bounds.contains(mouseX, mouseY)) {
                    clearSearchFocus();
                    selectCategory(TABS[index]);
                    return true;
                }
            }
        }

        int trackX = this.leftPos + SCROLLBAR_X;
        int trackY = this.topPos + SCROLLBAR_Y;
        if (click.button() == InputConstants.MOUSE_BUTTON_LEFT
                && mouseX >= trackX && mouseX < trackX + 12
                && mouseY >= trackY && mouseY < trackY + SCROLLBAR_HEIGHT) {
            clearSearchFocus();
            syncScrollStateFromMenu();
            if (this.pendingViewSyncs == 0 && this.menu.getMaxRows() > 0) {
                this.scrolling = true;
                updateScrollFromMouse(mouseY);
            }
            return true;
        }

        int shopSlot = getShopSlotAt(mouseX, mouseY);
        if (shopSlot >= 0) {
            clearSearchFocus();
            if (click.button() == InputConstants.MOUSE_BUTTON_LEFT
                    || click.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
                if (!this.menu.getCarried().isEmpty()) {
                    ClientPlayNetworking.send(new ShopTransactionPayload(shopSlot, false));
                    return true;
                }
                boolean buyStack = click.button() == InputConstants.MOUSE_BUTTON_RIGHT || click.hasShiftDown();
                Slot slot = this.menu.slots.get(shopSlot);
                if (slot != null && slot.hasItem()) {
                    ItemStack stack = slot.getItem();
                    long unitPrice = (this.selectedCategory == ShopCategory.BUYBACK)
                            ? this.menu.getBuybackUnitPrice(slot.index)
                            : VCoinsPricing.getPrice(stack);
                    int amount = selectedCategory == ShopCategory.BUYBACK ? stack.getCount() : (buyStack ? stack.getMaxStackSize() : 1);
                    long totalCost = safeMultiply(unitPrice, amount);

                    if (purchaseConfirm.checkOrArm(shopSlot, buyStack, stack, totalCost, this.minecraft)) {
                        ClientPlayNetworking.send(new ShopTransactionPayload(shopSlot, buyStack));
                        if (this.selectedCategory != ShopCategory.BUYBACK) {
                            long now = System.currentTimeMillis();
                            this.holdBuySlot = shopSlot;
                            this.holdBuyStack = buyStack;
                            this.holdBuyStartMs = now;
                            this.holdBuyLastRepeatMs = now;
                        }
                    }
                }
            }
            return true;
        }

        // Player inventory gestures: Ctrl+Shift+Click or Shift+Double-Click sells all matching stacks;
        // Shift+Left-Drag swipe-sells across unprotected slots.
        int playerSlot = getPlayerSlotAt(mouseX, mouseY);
        if (playerSlot >= VTradeScreenHandler.SHOP_SLOT_COUNT
                && click.button() == InputConstants.MOUSE_BUTTON_LEFT
                && click.hasShiftDown()
                && this.menu.getCarried().isEmpty()) {
            clearSearchFocus();
            long now = System.currentTimeMillis();
            if (click.hasControlDown()) {
                Slot slot = this.menu.slots.get(playerSlot);
                if (slot != null && slot.hasItem()) {
                    this.swipeFlashUntil.put(playerSlot, now + 240L);
                    ClientPlayNetworking.send(new ShopActionPayload("SELL_MATCHING_SLOT", Integer.toString(playerSlot)));
                }
                this.lastShiftClickSlot = -1;
                return true;
            }
            if (playerSlot == this.lastShiftClickSlot && now - this.lastShiftClickMs <= DOUBLE_CLICK_MS) {
                this.lastShiftClickSlot = -1;
                this.swipeFlashUntil.put(playerSlot, now + 240L);
                ClientPlayNetworking.send(new ShopActionPayload("SELL_LAST_MATCHING", ""));
                return true;
            }
            this.lastShiftClickSlot = playerSlot;
            this.lastShiftClickMs = now;
            this.swipeSelling = true;
            this.swipeSoldSlots.clear();
            this.swipeSoldSlots.add(playerSlot);
            Slot clickedSlot = this.menu.slots.get(playerSlot);
            if (clickedSlot != null && clickedSlot.hasItem() && VCoinsPricing.getSellPrice(clickedSlot.getItem()) > 0) {
                this.swipeFlashUntil.put(playerSlot, now + 240L);
            }
            return super.mouseClicked(click, doubled);
        }

        return super.mouseClicked(click, doubled);
    }

    @Override
    public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent click, double deltaX, double deltaY) {
        this.lastMouseX = click.x();
        this.lastMouseY = click.y();
        if (this.scrolling) {
            syncScrollStateFromMenu();
            if (this.pendingViewSyncs > 0 || this.menu.getMaxRows() <= 0) {
                this.scrolling = false;
                return true;
            }
            updateScrollFromMouse(click.y());
            return true;
        }
        if (this.swipeSelling && click.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            if (!click.hasShiftDown()) {
                this.swipeSelling = false;
                this.swipeSoldSlots.clear();
                return true;
            }
            int playerSlot = getPlayerSlotAt(click.x(), click.y());
            if (playerSlot >= VTradeScreenHandler.SHOP_SLOT_COUNT && this.swipeSoldSlots.add(playerSlot)) {
                Slot slot = this.menu.slots.get(playerSlot);
                if (slot != null && slot.hasItem()
                        && !VTradeScreenHandler.isProtectedFromBulkSell(slot.getItem())
                        && VCoinsPricing.getSellPrice(slot.getItem()) > 0) {
                    this.swipeFlashUntil.put(playerSlot, System.currentTimeMillis() + 240L);
                    ClientPlayNetworking.send(new ShopActionPayload("SWIPE_SELL", Integer.toString(playerSlot)));
                }
            }
            return true;
        }
        if (this.holdBuySlot >= 0) {
            if (getShopSlotAt(click.x(), click.y()) != this.holdBuySlot) {
                this.holdBuySlot = -1;
            }
            return true;
        }
        return super.mouseDragged(click, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(net.minecraft.client.input.MouseButtonEvent click) {
        if (this.holdBuySlot >= 0 && (click.button() == InputConstants.MOUSE_BUTTON_LEFT
                || click.button() == InputConstants.MOUSE_BUTTON_RIGHT)) {
            this.holdBuySlot = -1;
        }
        if (click.button() == InputConstants.MOUSE_BUTTON_LEFT && this.swipeSelling) {
            this.swipeSelling = false;
            this.swipeSoldSlots.clear();
            return true;
        }
        if (click.button() == InputConstants.MOUSE_BUTTON_LEFT && this.scrolling) {
            this.scrolling = false;
            return true;
        }
        return super.mouseReleased(click);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (verticalAmount == 0.0) {
            return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
        }

        // Scroll over category tab bar: cycle tabs
        for (int index = 0; index < TABS.length; index++) {
            if (getTabBounds(index).contains(mouseX, mouseY)) {
                clearSearchFocus();
                cycleCategory(verticalAmount > 0.0 ? -1 : 1);
                return true;
            }
        }

        // Alt + Scroll over a shop or inventory item: fine-grained +1 Buy (up) / -1 Sell (down)
        boolean altDown = this.minecraft != null && this.minecraft.hasAltDown();
        if (altDown && this.menu.getCarried().isEmpty()) {
            long now = System.currentTimeMillis();
            if (now - this.lastWheelTradeMs < WHEEL_TRADE_COOLDOWN_MS) {
                return true;
            }
            int shopSlot = getShopSlotAt(mouseX, mouseY);
            if (shopSlot >= 0 && this.selectedCategory != ShopCategory.BUYBACK) {
                Slot slot = this.menu.slots.get(shopSlot);
                if (slot != null && slot.hasItem()) {
                    this.lastWheelTradeMs = now;
                    clearSearchFocus();
                    if (verticalAmount > 0.0) {
                        ItemStack stack = slot.getItem();
                        long unitPrice = VCoinsPricing.getPrice(stack);
                        if (unitPrice > 0L && purchaseConfirm.checkOrArm(shopSlot, false, stack, unitPrice, this.minecraft)) {
                            ClientPlayNetworking.send(new ShopTransactionPayload(shopSlot, false));
                        }
                    } else {
                        ClientPlayNetworking.send(new ShopActionPayload("SELL_ONE_SHOP", Integer.toString(shopSlot)));
                    }
                    return true;
                }
            }
            int playerSlot = getPlayerSlotAt(mouseX, mouseY);
            if (playerSlot >= VTradeScreenHandler.SHOP_SLOT_COUNT) {
                Slot slot = this.menu.slots.get(playerSlot);
                if (slot != null && slot.hasItem()) {
                    this.lastWheelTradeMs = now;
                    clearSearchFocus();
                    if (verticalAmount > 0.0) {
                        ItemStack stack = slot.getItem();
                        if (stack.getComponentsPatch().isEmpty() && VCoinsPricing.isTradeable(stack.getItem())) {
                            long unitPrice = VCoinsPricing.getPrice(new ItemStack(stack.getItem()));
                            if (unitPrice > 0L && purchaseConfirm.checkOrArm(playerSlot, false, stack, unitPrice, this.minecraft)) {
                                ClientPlayNetworking.send(new ShopActionPayload("BUY_ONE_INV", Integer.toString(playerSlot)));
                            }
                        }
                    } else if (VCoinsPricing.getSellPrice(slot.getItem()) > 0L) {
                        this.swipeFlashUntil.put(playerSlot, now + 180L);
                        ClientPlayNetworking.send(new ShopActionPayload("SELL_ONE_SLOT", Integer.toString(playerSlot)));
                    }
                    return true;
                }
            }
        }

        syncScrollStateFromMenu();
        if (this.pendingViewSyncs > 0) {
            return true;
        }
        int maxRows = this.menu.getMaxRows();
        if (maxRows > 0) {
            boolean shiftDown = this.minecraft != null && this.minecraft.hasShiftDown();
            int step = shiftDown ? VTradeScreenHandler.SHOP_ROWS : 1;
            int currentOffset = Math.round(this.scrollPosition * maxRows);
            int nextOffset = Math.max(0, Math.min(maxRows, currentOffset - (int) Math.signum(verticalAmount) * step));
            setScrollOffset(nextOffset, maxRows);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    private void cycleCategory(int delta) {
        int current = 0;
        for (int i = 0; i < TABS.length; i++) {
            if (TABS[i] == this.selectedCategory) {
                current = i;
                break;
            }
        }
        int next = Math.floorMod(current + delta, TABS.length);
        selectCategory(TABS[next]);
    }

    private void openPriceHistoryFor(ItemStack stack) {
        if (this.minecraft != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), 1.1f));
        }
        VPriceHistoryScreen.setInitialItem(stack);
        ClientPlayNetworking.send(new ShopActionPayload("PRICE_HISTORY", ""));
    }

    private int getPlayerSlotAt(double mouseX, double mouseY) {
        for (int i = VTradeScreenHandler.SHOP_SLOT_COUNT; i < this.menu.slots.size(); i++) {
            Slot slot = this.menu.slots.get(i);
            int sx = this.leftPos + slot.x;
            int sy = this.topPos + slot.y;
            if (mouseX >= sx - 1 && mouseX < sx + SLOT_SIZE + 1 && mouseY >= sy - 1 && mouseY < sy + SLOT_SIZE + 1) {
                return i;
            }
        }
        return -1;
    }

    private void updateScrollFromMouse(double mouseY) {
        int maxRows = this.menu.getMaxRows();
        if (maxRows <= 0) return;
        int trackY = this.topPos + SCROLLBAR_Y;
        float travel = SCROLLBAR_HEIGHT - SCROLL_THUMB_HEIGHT;
        float value = (float) ((mouseY - trackY - SCROLL_THUMB_HEIGHT / 2.0) / travel);
        this.scrollPosition = Math.max(0.0f, Math.min(1.0f, value));
        setScrollOffset(Math.round(this.scrollPosition * maxRows), maxRows);
    }

    private void setScrollOffset(int offset, int maxRows) {
        int clampedOffset = maxRows <= 0 ? 0 : Math.max(0, Math.min(offset, maxRows));
        this.scrollPosition = maxRows <= 0 ? 0.0f : (float) clampedOffset / maxRows;
        if (clampedOffset == this.lastScrollOffset) return;
        this.lastScrollOffset = clampedOffset;
        this.purchaseConfirm.reset();
        ClientPlayNetworking.send(new ShopActionPayload("SCROLL", Integer.toString(clampedOffset)));
    }

    private int getShopSlotAt(double mouseX, double mouseY) {
        double localX = mouseX - (this.leftPos + SHOP_X);
        double localY = mouseY - (this.topPos + SHOP_Y);
        if (localX < 0 || localY < 0) return -1;
        int column = (int) (localX / SLOT_SPACING);
        int row = (int) (localY / SLOT_SPACING);
        if (column >= VTradeScreenHandler.SHOP_COLUMNS || row >= VTradeScreenHandler.SHOP_ROWS) return -1;
        if (localX - column * SLOT_SPACING >= SLOT_SIZE || localY - row * SLOT_SPACING >= SLOT_SIZE) return -1;
        return column + row * VTradeScreenHandler.SHOP_COLUMNS;
    }

    @Override
    public boolean keyPressed(net.minecraft.client.input.KeyEvent keyInput) {
        if (!this.searchBox.isFocused() && (keyInput.key() == InputConstants.KEY_SPACE || keyInput.key() == InputConstants.KEY_RETURN || keyInput.key() == InputConstants.KEY_NUMPADENTER)) {
            if (purchaseConfirm.handleKeyPress((slot, buyStack) -> {
                ClientPlayNetworking.send(new ShopTransactionPayload(slot, buyStack));
                if (this.minecraft != null) {
                    this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), 1.0f));
                }
            })) {
                return true;
            }
        }
        if (this.searchBox.keyPressed(keyInput)) return true;
        if (this.searchBox.isFocused() && !keyInput.isEscape()) return true;
        return super.keyPressed(keyInput);
    }

    @Override
    public boolean charTyped(net.minecraft.client.input.CharacterEvent charInput) {
        if (charInput.isAllowedChatCharacter() && !this.searchBox.isFocused()) {
            this.setFocused(this.searchBox);
        }
        if (this.searchBox.charTyped(charInput)) return true;
        return super.charTyped(charInput);
    }

    private TabBounds getTabBounds(int index) {
        boolean top = index < TOP_TAB_COUNT;
        int tabIndex = top ? index : index - TOP_TAB_COUNT;
        int tabX = this.leftPos + 20 + tabIndex * (TAB_WIDTH + TAB_GAP);
        int tabY = top ? this.topPos - TAB_HEIGHT + 4 : this.topPos + this.imageHeight - 4;
        return new TabBounds(tabX, tabY, TAB_WIDTH, TAB_HEIGHT);
    }

    private static Item getTabIcon(ShopCategory category) {
        return switch (category) {
            case ALL -> Items.COMPASS;
            case BUILDING -> Items.BRICKS;
            case COLORED -> Items.WOOL.cyan();
            case NATURAL -> Items.GRASS_BLOCK;
            case FUNCTIONAL -> Items.CRAFTING_TABLE;
            case REDSTONE -> Items.REDSTONE;
            case TOOLS -> Items.DIAMOND_PICKAXE;
            case COMBAT -> Items.DIAMOND_SWORD;
            case FOOD -> Items.GOLDEN_APPLE;
            case INGREDIENTS -> Items.IRON_INGOT;
            case SPAWN_EGGS -> Items.PIG_SPAWN_EGG;
            case MISC -> Items.BUNDLE;
            case BLACK_MARKET -> Items.NETHER_STAR;
            case BUYBACK -> Items.CHEST;
        };
    }

    private static Component getTabName(ShopCategory category) {
        return Component.translatable("vcoins.tab." + category.name().toLowerCase(Locale.ROOT));
    }

    private static String formatNumber(long value) {
        return String.format(Locale.ROOT, "%,d", value);
    }

    private static long safeMultiply(long value, int count) {
        try {
            return Math.multiplyExact(value, (long) count);
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    private record TabBounds(int x, int y, int width, int height) {
        private boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + height;
        }
    }
}
