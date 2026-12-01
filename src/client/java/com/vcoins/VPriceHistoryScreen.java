package com.vcoins;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Dedicated market price-history screen: searchable catalogue sorted by live volatility / gainers /
 * losers on the left, interactive 4-minute and 2-hour price chart with crosshair readout and live
 * quote cards on the right.
 */
public final class VPriceHistoryScreen extends VeloriaContainerScreen<VPriceHistoryMenu> {
    private static final int PANEL_W = 356;
    private static final int PANEL_H = 250;

    private static final int LIST_X = 10;
    private static final int LIST_Y = 68;
    private static final int LIST_W = 126;
    private static final int LIST_H = 172;
    private static final int LIST_CONTENT_W = 118;
    private static final int SCROLLBAR_X = LIST_X + LIST_W - 6;
    private static final int SCROLLBAR_Y = LIST_Y + 1;
    private static final int SCROLLBAR_W = 5;
    private static final int SCROLLBAR_H = LIST_H - 2;
    private static final int VISIBLE_ROWS = 9;
    private static final int ROW_H = 19;

    private static final int RIGHT_X = 142;
    private static final int RIGHT_W = 204;
    private static final int CHART_CARD_Y = 70;
    private static final int CHART_CARD_H = 114;
    private static final int PLOT_X = RIGHT_X + 5;
    private static final int PLOT_Y = CHART_CARD_Y + 16;
    private static final int PLOT_W = RIGHT_W - 10;
    private static final int PLOT_H = 82;

    private enum FilterMode { MOVERS, GAINERS, LOSERS }

    private record CatalogItem(ItemStack stack, String key, long referencePrice) {}

    private record DisplayRow(ItemStack stack, String key, long referencePrice, int percentChange,
                              VMarketEngine.TrendDirection direction) {}

    private static ItemStack pendingInitialItem = ItemStack.EMPTY;

    static void setInitialItem(ItemStack stack) {
        pendingInitialItem = (stack == null || stack.isEmpty()) ? ItemStack.EMPTY : stack.copyWithCount(1);
    }

    private final List<CatalogItem> catalog = new ArrayList<>();
    private final List<DisplayRow> visibleRows = new ArrayList<>();

    private EditBox searchBox;
    private String searchText = "";
    private FilterMode filterMode = FilterMode.MOVERS;
    private boolean longRange = false;

    private Button liveRangeButton;
    private Button longRangeButton;
    private Button moversButton;
    private Button gainersButton;
    private Button losersButton;

    private ItemStack selectedStack = ItemStack.EMPTY;
    private String selectedKey = "";
    private long selectedReferencePrice = 0L;

    private int scrollOffset = 0;
    private boolean draggingScrollbar = false;
    private long lastSortEpoch = Long.MIN_VALUE;
    private long lastSortGeneration = Long.MIN_VALUE;

    // Crosshair readout populated during background draw and displayed in extractTooltip.
    private boolean crosshairActive;
    private long crosshairPrice;
    private long crosshairLow;
    private long crosshairHigh;
    private long crosshairAgeSeconds;
    private boolean crosshairLongRange;

    public VPriceHistoryScreen(VPriceHistoryMenu menu, Inventory inventory, Component title) {
        super(menu, inventory, title, PANEL_W, PANEL_H);
        this.titleLabelX = 1000;
        this.inventoryLabelX = 1000;
    }

    @Override
    protected void init() {
        super.init();
        if (catalog.isEmpty()) {
            buildCatalog();
        }

        addRenderableWidget(VeloriaButton.create(Component.translatable("vcoins.back_to_shop"), button -> {
            playClick(1.0f);
            ClientPlayNetworking.send(new OpenShopPayload());
        }).bounds(leftPos + 10, topPos + 8, 48, 18).build());

        liveRangeButton = addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.history.range_live"), button -> setRange(false))
                .bounds(leftPos + 256, topPos + 8, 43, 18).build());

        longRangeButton = addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.history.range_long"), button -> setRange(true))
                .bounds(leftPos + 303, topPos + 8, 43, 18).build());

        if (searchBox != null) {
            searchText = searchBox.getValue();
        }
        searchBox = new EditBox(font, leftPos + LIST_X, topPos + 32, LIST_W, 15,
                Component.translatable("vcoins.search"));
        searchBox.setMaxLength(50);
        searchBox.setHint(Component.translatable("vcoins.search"));
        if (!searchText.isEmpty()) {
            searchBox.setValue(searchText);
        }
        searchBox.setResponder(this::onSearchChanged);
        addRenderableWidget(searchBox);

        moversButton = addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.history.filter.movers"), button -> setFilter(FilterMode.MOVERS))
                .bounds(leftPos + 10, topPos + 50, 42, 15).build());
        gainersButton = addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.history.filter.up"), button -> setFilter(FilterMode.GAINERS))
                .bounds(leftPos + 54, topPos + 50, 40, 15).build());
        losersButton = addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.history.filter.down"), button -> setFilter(FilterMode.LOSERS))
                .bounds(leftPos + 96, topPos + 50, 40, 15).build());

        rebuildVisibleRows();

        if (!pendingInitialItem.isEmpty()) {
            ItemStack initial = pendingInitialItem;
            pendingInitialItem = ItemStack.EMPTY;
            long ref = VCoinsPricing.getReferencePrice(initial);
            if (ref > 0L) {
                selectItem(initial, VCoinsPricing.getMarketKey(initial), ref);
                scrollToSelected();
            }
        }
        if (selectedStack.isEmpty() && !visibleRows.isEmpty()) {
            DisplayRow first = visibleRows.getFirst();
            selectItem(first.stack(), first.key(), first.referencePrice());
        }
    }

    private void buildCatalog() {
        VCoinsPricing.ensureInitialized();
        catalog.clear();
        for (Item item : BuiltInRegistries.ITEM) {
            if (item == Items.AIR || !VCoinsPricing.isTradeable(item)) continue;
            ItemStack stack = new ItemStack(item);
            long ref = VCoinsPricing.getReferencePrice(stack);
            if (ref <= 0L) continue;
            String key = VCoinsPricing.getMarketKey(stack);
            catalog.add(new CatalogItem(stack, key, ref));
        }
    }

    private void setRange(boolean nextLongRange) {
        if (this.longRange == nextLongRange) return;
        this.longRange = nextLongRange;
        playClick(nextLongRange ? 1.12f : 0.94f);
    }

    private void setFilter(FilterMode mode) {
        if (this.filterMode == mode) return;
        this.filterMode = mode;
        this.scrollOffset = 0;
        clearSearchFocus();
        playClick(1.0f);
        rebuildVisibleRows();
    }

    private void onSearchChanged(String query) {
        this.searchText = query == null ? "" : query;
        this.scrollOffset = 0;
        rebuildVisibleRows();
    }

    private void selectItem(ItemStack stack, String key, long referencePrice) {
        this.selectedStack = stack.copyWithCount(1);
        this.selectedKey = key;
        this.selectedReferencePrice = referencePrice;
        if (!key.isEmpty()) {
            PriceHistoryClient.pollImmediate(key);
        }
    }

    private void scrollToSelected() {
        if (selectedKey.isEmpty()) return;
        for (int i = 0; i < visibleRows.size(); i++) {
            if (visibleRows.get(i).key().equals(selectedKey)) {
                int maxScroll = Math.max(0, visibleRows.size() - VISIBLE_ROWS);
                if (i < scrollOffset || i >= scrollOffset + VISIBLE_ROWS) {
                    scrollOffset = Math.clamp(i - 2, 0, maxScroll);
                }
                return;
            }
        }
    }

    private void rebuildVisibleRows() {
        lastSortEpoch = VMarketEngine.getEffectiveEpochSecond();
        lastSortGeneration = VMarketEngine.currentCacheGeneration();
        visibleRows.clear();

        String query = searchText.trim();
        boolean hasQuery = !query.isEmpty();

        for (CatalogItem item : catalog) {
            if (hasQuery && !VeloriaShopSearch.matches(item.stack(), query)) continue;
            var trend = VMarketEngine.getTrend(item.key());
            int pct = trend.percentChange();
            if (!hasQuery) {
                if (filterMode == FilterMode.GAINERS && pct <= 0) continue;
                if (filterMode == FilterMode.LOSERS && pct >= 0) continue;
            }
            visibleRows.add(new DisplayRow(item.stack(), item.key(), item.referencePrice(), pct, trend.direction()));
        }

        // If nobody is currently rising/falling in a fresh world, fall back gracefully to full list sorted by trend.
        if (visibleRows.isEmpty() && !hasQuery && filterMode != FilterMode.MOVERS) {
            for (CatalogItem item : catalog) {
                var trend = VMarketEngine.getTrend(item.key());
                visibleRows.add(new DisplayRow(item.stack(), item.key(), item.referencePrice(),
                        trend.percentChange(), trend.direction()));
            }
        }

        Comparator<DisplayRow> comparator = switch (filterMode) {
            case MOVERS -> Comparator.comparingInt((DisplayRow r) -> Math.abs(r.percentChange())).reversed()
                    .thenComparing(Comparator.comparingLong(DisplayRow::referencePrice).reversed());
            case GAINERS -> Comparator.comparingInt(DisplayRow::percentChange).reversed()
                    .thenComparing(Comparator.comparingLong(DisplayRow::referencePrice).reversed());
            case LOSERS -> Comparator.comparingInt(DisplayRow::percentChange)
                    .thenComparing(Comparator.comparingLong(DisplayRow::referencePrice).reversed());
        };
        visibleRows.sort(comparator);

        int maxScroll = Math.max(0, visibleRows.size() - VISIBLE_ROWS);
        scrollOffset = Math.clamp(scrollOffset, 0, maxScroll);
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        long epoch = VMarketEngine.getEffectiveEpochSecond();
        long gen = VMarketEngine.currentCacheGeneration();
        if (epoch != lastSortEpoch || gen != lastSortGeneration) {
            rebuildVisibleRows();
        }
        if (!selectedKey.isEmpty()) {
            PriceHistoryClient.pollImmediate(selectedKey);
        }
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        super.extractBackground(g, mouseX, mouseY, delta);
        crosshairActive = false;

        InventoryTextures.panel(g, leftPos, topPos, imageWidth, imageHeight);
        g.centeredText(font, Component.translatable("vcoins.history.title"), leftPos + 157, topPos + 13, 0xFFFFDA8A);

        highlightActiveButton(g, longRange ? longRangeButton : liveRangeButton);
        highlightActiveButton(g, switch (filterMode) {
            case MOVERS -> moversButton;
            case GAINERS -> gainersButton;
            case LOSERS -> losersButton;
        });

        drawItemList(g, mouseX, mouseY);
        drawRightDetail(g, mouseX, mouseY);
        VeloriaMenuEffects.draw(g, leftPos, topPos, imageWidth, imageHeight);
    }

    private void highlightActiveButton(GuiGraphicsExtractor g, Button button) {
        if (button == null) return;
        InventoryTextures.frame(g, button.getX() - 1, button.getY() - 1,
                button.getWidth() + 2, button.getHeight() + 2, 0xFFFFD36B);
    }

    private void drawItemList(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        int lx = leftPos + LIST_X;
        int ly = topPos + LIST_Y;
        g.fill(lx, ly, lx + LIST_W, ly + LIST_H, 0x990A0714);
        InventoryTextures.frame(g, lx, ly, LIST_W, LIST_H, 0xFF4B3F5E);

        if (visibleRows.isEmpty()) {
            g.centeredText(font, Component.translatable("vcoins.history.empty"),
                    lx + LIST_W / 2, ly + LIST_H / 2 - 4, 0xFF8C849A);
            return;
        }

        int count = Math.min(VISIBLE_ROWS, visibleRows.size() - scrollOffset);
        for (int i = 0; i < count; i++) {
            int rowIndex = scrollOffset + i;
            DisplayRow row = visibleRows.get(rowIndex);
            int rowY = ly + 1 + i * ROW_H;
            boolean isSelected = row.key().equals(selectedKey);
            boolean isHovered = mouseX >= lx + 1 && mouseX < lx + 1 + LIST_CONTENT_W
                    && mouseY >= rowY && mouseY < rowY + ROW_H;

            if (isSelected) {
                g.fill(lx + 1, rowY, lx + 1 + LIST_CONTENT_W, rowY + ROW_H, 0xCC2A2044);
                g.fill(lx + 1, rowY, lx + 3, rowY + ROW_H, 0xFFFFD36B);
                InventoryTextures.frame(g, lx + 1, rowY, LIST_CONTENT_W, ROW_H, 0x88D4AF37);
            } else if (isHovered) {
                g.fill(lx + 1, rowY, lx + 1 + LIST_CONTENT_W, rowY + ROW_H, 0x88241E3A);
            } else if ((rowIndex & 1) == 1) {
                g.fill(lx + 1, rowY, lx + 1 + LIST_CONTENT_W, rowY + ROW_H, 0x26000000);
            }

            g.item(row.stack(), lx + 3, rowY + 1);

            int pct = row.percentChange();
            String pctText = pct > 0 ? "+" + pct + "%" : pct + "%";
            int pctColor = pct > 300 ? 0xFFFFD36B
                    : pct > 0 ? PriceChartTooltip.COLOR_UP
                    : pct < 0 ? PriceChartTooltip.COLOR_DOWN : 0xFF9C96AA;
            int pctW = font.width(pctText);
            g.text(font, pctText, lx + LIST_CONTENT_W - pctW - 2, rowY + 5, pctColor, false);

            int maxNameW = Math.max(12, LIST_CONTENT_W - 23 - pctW - 4);
            String rawName = row.stack().getHoverName().getString();
            String trimmed = font.plainSubstrByWidth(rawName, maxNameW);
            if (trimmed.length() < rawName.length() && maxNameW > 14) {
                trimmed = font.plainSubstrByWidth(rawName, maxNameW - font.width("…")) + "…";
            }
            g.text(font, trimmed, lx + 21, rowY + 5, isSelected ? 0xFFFFE59E : 0xFFE3DDEC, false);
        }

        // Slim scrollbar
        int sx = leftPos + SCROLLBAR_X;
        int sy = topPos + SCROLLBAR_Y;
        g.fill(sx, sy, sx + SCROLLBAR_W, sy + SCROLLBAR_H, 0xAA06040D);
        int maxScroll = Math.max(0, visibleRows.size() - VISIBLE_ROWS);
        if (maxScroll > 0) {
            int thumbH = Math.max(18, (int) Math.round(SCROLLBAR_H * ((double) VISIBLE_ROWS / visibleRows.size())));
            int travel = SCROLLBAR_H - thumbH;
            int thumbY = sy + (int) Math.round(travel * ((double) scrollOffset / maxScroll));
            g.fill(sx + 1, thumbY, sx + SCROLLBAR_W - 1, thumbY + thumbH, draggingScrollbar ? 0xFFFFDA8A : 0xFFB89652);
        } else {
            g.fill(sx + 1, sy + 1, sx + SCROLLBAR_W - 1, sy + SCROLLBAR_H - 1, 0x336C647E);
        }
    }

    private void drawRightDetail(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        int rx = leftPos + RIGHT_X;
        int headerY = topPos + 32;

        // 1. Selected Item Header Card
        g.fill(rx, headerY, rx + RIGHT_W, headerY + 34, 0x990A0714);
        InventoryTextures.frame(g, rx, headerY, RIGHT_W, 34, 0xFF5A4A36);

        if (selectedStack.isEmpty()) {
            g.centeredText(font, Component.translatable("vcoins.history.select_hint"),
                    rx + RIGHT_W / 2, headerY + 13, 0xFF9C96AA);
            return;
        }

        // Recessed icon frame
        g.fill(rx + 6, headerY + 7, rx + 26, headerY + 27, 0xCC120E20);
        InventoryTextures.frame(g, rx + 6, headerY + 7, 20, 20, 0xFF8A7045);
        g.item(selectedStack, rx + 8, headerY + 9);

        String itemName = selectedStack.getHoverName().getString();
        String trimmedName = font.plainSubstrByWidth(itemName, RIGHT_W - 38);
        if (trimmedName.length() < itemName.length()) {
            trimmedName = font.plainSubstrByWidth(itemName, RIGHT_W - 44) + "…";
        }
        g.text(font, trimmedName, rx + 31, headerY + 6, 0xFFFFE59E, true);

        var trend = VMarketEngine.getTrend(selectedStack);
        String reasonStr = trend.reasonKey().isEmpty() ? "" : " · " + Component.translatable(trend.reasonKey()).getString();
        Component subtitle = trend.getBadge().copy().append(Component.literal(reasonStr).withStyle(ChatFormatting.GRAY));
        g.text(font, Component.literal(font.plainSubstrByWidth(subtitle.getString(), RIGHT_W - 38))
                .withStyle(trend.direction().getColor()), rx + 31, headerY + 19, 0xFFFFFFFF, false);

        // 2. Large Interactive Price Chart Card
        int cardY = topPos + CHART_CARD_Y;
        g.fill(rx, cardY, rx + RIGHT_W, cardY + CHART_CARD_H, 0xAA080612);
        InventoryTextures.frame(g, rx, cardY, RIGHT_W, CHART_CARD_H, 0xFF5A4A36);

        long currentBuy = VCoinsPricing.getPrice(selectedStack);
        long currentSell = VCoinsPricing.getSellPrice(selectedStack);
        long refPrice = selectedReferencePrice > 0L ? selectedReferencePrice : VCoinsPricing.getReferencePrice(selectedStack);

        PriceHistoryClient.Entry entry = PriceHistoryClient.pollImmediate(selectedKey);
        PriceChartTooltip.Geometry geo = null;
        if (entry != null && entry.hasData()) {
            geo = entry.geometry;
            if (geo == null || !geo.matches(entry, longRange, refPrice, currentBuy)) {
                geo = PriceChartTooltip.Geometry.build(entry, longRange, refPrice, currentBuy);
                entry.geometry = geo;
            }
        }

        String chartTitle = geo != null ? geo.title : Component.translatable("vcoins.chart.title",
                PriceChartTooltip.formatSpan(longRange
                        ? (long) VMarketHistory.LONG_CAPACITY * VMarketHistory.LONG_INTERVAL_SECONDS
                        : (long) VMarketHistory.LIVE_CAPACITY * VMarketHistory.LIVE_INTERVAL_SECONDS)).getString();
        g.text(font, chartTitle, rx + 6, cardY + 4, PriceChartTooltip.COLOR_TITLE, true);

        int plotX = leftPos + PLOT_X;
        int plotY = topPos + PLOT_Y;
        g.fill(plotX, plotY, plotX + PLOT_W, plotY + PLOT_H, 0xCC04030B);
        InventoryTextures.frame(g, plotX - 1, plotY - 1, PLOT_W + 2, PLOT_H + 2, 0x33D4AF37);

        // Horizontal gridlines (25%, 50%, 75%)
        g.fill(plotX, plotY + PLOT_H / 4, plotX + PLOT_W, plotY + PLOT_H / 4 + 1, 0x12FFFFFF);
        g.fill(plotX, plotY + PLOT_H / 2, plotX + PLOT_W, plotY + PLOT_H / 2 + 1, 0x1CFFFFFF);
        g.fill(plotX, plotY + (PLOT_H * 3) / 4, plotX + PLOT_W, plotY + (PLOT_H * 3) / 4 + 1, 0x12FFFFFF);

        String windowLowHigh = "—";
        if (geo == null || !geo.drawable()) {
            String status = geo == null
                    ? Component.translatable("vcoins.chart.loading").getString()
                    : Component.translatable("vcoins.chart.collecting").getString();
            g.centeredText(font, Component.literal(status), plotX + PLOT_W / 2, plotY + PLOT_H / 2 - 4, PriceChartTooltip.COLOR_MUTED);
        } else {
            geo.layout(PLOT_W, PLOT_H);
            g.text(font, geo.change, rx + RIGHT_W - font.width(geo.change) - 6, cardY + 4, geo.lineColor, true);

            if (geo.referenceY >= 0) {
                int refLineY = plotY + geo.referenceY;
                for (int dx = 0; dx < PLOT_W; dx += 6) {
                    g.fill(plotX + dx, refLineY, Math.min(plotX + PLOT_W, plotX + dx + 3), refLineY + 1, 0x88D4AF37);
                }
            }

            int rgb = geo.lineColor & 0x00FFFFFF;
            if (geo.longRange) {
                PriceChartTooltip.Renderer.fillRuns(g, plotX, plotY, PLOT_H, geo.bandTop, geo.bandBottom, 0x36000000 | rgb);
            }
            PriceChartTooltip.Renderer.fillRuns(g, plotX, plotY, PLOT_H, geo.areaTop, null, 0x28000000 | rgb);

            for (int c = 0; c < PLOT_W; c++) {
                int yTop = plotY + geo.lineTop[c];
                int yBot = Math.min(plotY + PLOT_H - 1, plotY + geo.lineBottom[c] + 1);
                g.fill(plotX + c, yTop, plotX + c + 1, yBot + 1, geo.lineColor);
            }

            // Live point marker
            int lastY = plotY + geo.areaTop[PLOT_W - 1];
            g.fill(plotX + PLOT_W - 3, lastY - 1, plotX + PLOT_W, lastY + 2, 0xFFFFFFFF);

            // High / Low price badges inside left side of plot
            String highLabel = PriceChartTooltip.compact(Math.round(geo.dataMax));
            String lowLabel = PriceChartTooltip.compact(Math.round(geo.dataMin));
            drawMiniLabel(g, plotX + 3, plotY + 2, highLabel, 0xFFB8E8C8);
            drawMiniLabel(g, plotX + 3, plotY + PLOT_H - 11, lowLabel, 0xFFE8B8B8);

            // X-axis time span labels
            int interval = longRange ? entry.longIntervalSeconds : entry.liveIntervalSeconds;
            int pointCount = longRange ? entry.close.length : entry.live.length;
            long totalSeconds = Math.max(interval, (long) Math.max(1, pointCount - 1) * interval);
            String startLabel = "-" + PriceChartTooltip.formatSpan(totalSeconds);
            String midLabel = "-" + PriceChartTooltip.formatSpan(Math.max(1L, totalSeconds / 2L));
            String nowLabel = Component.translatable("vcoins.history.now").getString();
            int axisY = plotY + PLOT_H + 4;
            g.text(font, startLabel, plotX, axisY, 0xFF7D778E, false);
            g.text(font, midLabel, plotX + (PLOT_W - font.width(midLabel)) / 2, axisY, 0xFF7D778E, false);
            g.text(font, nowLabel, plotX + PLOT_W - font.width(nowLabel), axisY, 0xFFA69DB8, false);

            windowLowHigh = PriceChartTooltip.compact(Math.round(geo.dataMin))
                    + " – " + PriceChartTooltip.compact(Math.round(geo.dataMax));

            // Interactive crosshair on hover
            if (mouseX >= plotX && mouseX < plotX + PLOT_W && mouseY >= plotY && mouseY < plotY + PLOT_H) {
                int col = Math.clamp(mouseX - plotX, 0, PLOT_W - 1);
                int dotY = plotY + geo.areaTop[col];
                g.fill(plotX + col, plotY, plotX + col + 1, plotY + PLOT_H, 0x55FFFFFF);
                g.fill(plotX + col - 2, dotY - 2, plotX + col + 3, dotY + 3, geo.lineColor);
                g.fill(plotX + col - 1, dotY - 1, plotX + col + 2, dotY + 2, 0xFFFFFFFF);

                double t = col * (geo.values.length - 1.0) / Math.max(1, PLOT_W - 1);
                int sampleIdx = Math.clamp((int) Math.round(t), 0, geo.values.length - 1);
                crosshairActive = true;
                crosshairLongRange = geo.longRange;
                crosshairPrice = Math.round(geo.values[sampleIdx]);
                crosshairLow = geo.longRange ? Math.round(geo.lows[sampleIdx]) : crosshairPrice;
                crosshairHigh = geo.longRange ? Math.round(geo.highs[sampleIdx]) : crosshairPrice;
                crosshairAgeSeconds = Math.max(0L, Math.round((geo.values.length - 1 - sampleIdx) * (double) interval));
            }
        }

        // 3. 2x2 Live Metrics Grid
        int statsY = topPos + 188;
        int tileW = 100;
        int tileH = 24;
        drawStatTile(g, rx, statsY, tileW, tileH,
                Component.translatable("vcoins.history.stat.buy"),
                formatCoins(currentBuy), 0xFFFFD866);
        drawStatTile(g, rx + tileW + 4, statsY, tileW, tileH,
                Component.translatable("vcoins.history.stat.sell"),
                formatCoins(currentSell), 0xFF7BE8B4);
        drawStatTile(g, rx, statsY + tileH + 4, tileW, tileH,
                Component.translatable("vcoins.history.stat.base"),
                formatCoins(refPrice), 0xFFC8A96E);
        drawStatTile(g, rx + tileW + 4, statsY + tileH + 4, tileW, tileH,
                Component.translatable("vcoins.history.stat.range"),
                windowLowHigh, 0xFFE2DCEB);
    }

    private void drawMiniLabel(GuiGraphicsExtractor g, int x, int y, String text, int color) {
        int w = font.width(text);
        g.fill(x - 1, y - 1, x + w + 2, y + 9, 0xB8080612);
        g.text(font, text, x + 1, y, color, false);
    }

    private void drawStatTile(GuiGraphicsExtractor g, int x, int y, int w, int h,
                              Component label, String value, int valueColor) {
        g.fill(x, y, x + w, y + h, 0x990A0714);
        InventoryTextures.frame(g, x, y, w, h, 0xFF453A54);
        g.text(font, label, x + 5, y + 3, 0xFF9C94AD, false);
        String trimmedVal = font.plainSubstrByWidth(value, w - 10);
        g.text(font, trimmedVal, x + 5, y + 13, valueColor, true);
    }

    @Override
    protected void extractLabels(GuiGraphicsExtractor g, int mouseX, int mouseY) {}

    @Override
    protected void extractTooltip(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        if (crosshairActive) {
            List<Component> lines = new ArrayList<>(3);
            String timeText = crosshairAgeSeconds <= 0L
                    ? Component.translatable("vcoins.history.now").getString()
                    : "-" + formatAge(crosshairAgeSeconds);
            lines.add(Component.literal(timeText).withStyle(ChatFormatting.GOLD));
            lines.add(Component.translatable("vcoins.history.hover_price", formatCoins(crosshairPrice))
                    .withStyle(ChatFormatting.WHITE));
            if (crosshairLongRange && crosshairHigh > crosshairLow) {
                lines.add(Component.translatable("vcoins.chart.range",
                        formatCoins(crosshairLow), formatCoins(crosshairHigh)).withStyle(ChatFormatting.GRAY));
            }
            g.setTooltipForNextFrame(font, lines, java.util.Optional.empty(), mouseX, mouseY);
            return;
        }

        // Hovering a row in the item list shows full name & live buy/sell prices.
        int rowIdx = getListRowAt(mouseX, mouseY);
        if (rowIdx >= 0 && rowIdx < visibleRows.size()) {
            DisplayRow row = visibleRows.get(rowIdx);
            long buy = VCoinsPricing.getPrice(row.stack());
            long sell = VCoinsPricing.getSellPrice(row.stack());
            List<Component> lines = new ArrayList<>(3);
            lines.add(row.stack().getHoverName().copy().withStyle(ChatFormatting.GOLD));
            if (buy > 0L) {
                lines.add(Component.translatable("vcoins.tooltip.buy_price", formatCoins(buy))
                        .withStyle(ChatFormatting.YELLOW));
            }
            if (sell > 0L) {
                lines.add(Component.translatable("vcoins.tooltip.sell_price", formatCoins(sell))
                        .withStyle(ChatFormatting.GREEN));
            }
            g.setTooltipForNextFrame(font, lines, java.util.Optional.empty(), mouseX, mouseY);
        }
    }

    @Override
    public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent click, boolean doubled) {
        double mx = click.x();
        double my = click.y();

        // Right-click search box: instant clear & focus
        if (click.button() == InputConstants.MOUSE_BUTTON_RIGHT
                && searchBox != null && searchBox.isMouseOver(mx, my)) {
            if (!searchBox.getValue().isEmpty()) {
                searchBox.setValue("");
            }
            setFocused(searchBox);
            playClick(1.15f);
            return true;
        }

        // Mouse Back side button (button 3): return to Shop
        if (click.button() == 3) {
            playClick(0.95f);
            ClientPlayNetworking.send(new OpenShopPayload());
            return true;
        }

        if (click.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            int sx = leftPos + SCROLLBAR_X - 1;
            int sy = topPos + SCROLLBAR_Y;
            if (mx >= sx && mx < sx + SCROLLBAR_W + 2 && my >= sy && my < sy + SCROLLBAR_H) {
                clearSearchFocus();
                draggingScrollbar = true;
                updateScrollFromMouse(my);
                return true;
            }

            int rowIdx = getListRowAt(mx, my);
            if (rowIdx >= 0 && rowIdx < visibleRows.size()) {
                clearSearchFocus();
                DisplayRow row = visibleRows.get(rowIdx);
                selectItem(row.stack(), row.key(), row.referencePrice());
                playClick(1.05f);
                return true;
            }
        }

        return super.mouseClicked(click, doubled);
    }

    @Override
    public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent click, double deltaX, double deltaY) {
        if (draggingScrollbar) {
            updateScrollFromMouse(click.y());
            return true;
        }
        return super.mouseDragged(click, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(net.minecraft.client.input.MouseButtonEvent click) {
        if (click.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingScrollbar) {
            draggingScrollbar = false;
            return true;
        }
        return super.mouseReleased(click);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (verticalAmount != 0.0) {
            // Scroll over chart card: zoom in (4m) on scroll up, zoom out (2h) on scroll down
            int chartLeft = leftPos + RIGHT_X;
            int chartTop = topPos + CHART_CARD_Y;
            if (mouseX >= chartLeft && mouseX < chartLeft + RIGHT_W
                    && mouseY >= chartTop && mouseY < chartTop + CHART_CARD_H) {
                setRange(verticalAmount < 0.0);
                return true;
            }
            int maxScroll = Math.max(0, visibleRows.size() - VISIBLE_ROWS);
            if (maxScroll > 0) {
                boolean shiftDown = this.minecraft != null && this.minecraft.hasShiftDown();
                int step = shiftDown ? VISIBLE_ROWS : 2;
                scrollOffset = Math.clamp(scrollOffset - (int) Math.signum(verticalAmount) * step, 0, maxScroll);
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    @Override
    public boolean keyPressed(net.minecraft.client.input.KeyEvent keyInput) {
        if (!searchBox.isFocused() && !visibleRows.isEmpty()) {
            if (keyInput.key() == InputConstants.KEY_DOWN || keyInput.key() == InputConstants.KEY_UP) {
                int currentIdx = findSelectedIndex();
                int step = keyInput.key() == InputConstants.KEY_DOWN ? 1 : -1;
                int nextIdx = currentIdx < 0 ? 0 : Math.clamp(currentIdx + step, 0, visibleRows.size() - 1);
                DisplayRow row = visibleRows.get(nextIdx);
                selectItem(row.stack(), row.key(), row.referencePrice());
                scrollToSelected();
                return true;
            }
        }
        if (searchBox.keyPressed(keyInput)) return true;
        if (searchBox.isFocused() && !keyInput.isEscape()) return true;
        return super.keyPressed(keyInput);
    }

    @Override
    public boolean charTyped(net.minecraft.client.input.CharacterEvent charInput) {
        if (charInput.isAllowedChatCharacter() && !searchBox.isFocused()) {
            setFocused(searchBox);
        }
        if (searchBox.charTyped(charInput)) return true;
        return super.charTyped(charInput);
    }

    private int findSelectedIndex() {
        for (int i = 0; i < visibleRows.size(); i++) {
            if (visibleRows.get(i).key().equals(selectedKey)) return i;
        }
        return -1;
    }

    private int getListRowAt(double mx, double my) {
        int lx = leftPos + LIST_X + 1;
        int ly = topPos + LIST_Y + 1;
        if (mx < lx || mx >= lx + LIST_CONTENT_W || my < ly || my >= ly + VISIBLE_ROWS * ROW_H) {
            return -1;
        }
        int row = (int) ((my - ly) / ROW_H);
        int idx = scrollOffset + row;
        return idx >= 0 && idx < visibleRows.size() ? idx : -1;
    }

    private void updateScrollFromMouse(double my) {
        int maxScroll = Math.max(0, visibleRows.size() - VISIBLE_ROWS);
        if (maxScroll <= 0) {
            scrollOffset = 0;
            return;
        }
        double sy = topPos + SCROLLBAR_Y;
        double fraction = Math.clamp((my - sy) / Math.max(1.0, SCROLLBAR_H), 0.0, 1.0);
        scrollOffset = (int) Math.round(fraction * maxScroll);
    }

    private void clearSearchFocus() {
        if (getFocused() == searchBox) {
            setFocused(null);
        } else if (searchBox != null && searchBox.isFocused()) {
            searchBox.setFocused(false);
        }
    }

    private void playClick(float pitch) {
        if (minecraft != null) {
            minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), pitch));
        }
    }

    private static String formatCoins(long value) {
        return String.format(Locale.ROOT, "%,d V", value);
    }

    private static String formatAge(long seconds) {
        if (seconds < 60L) return seconds + "s";
        long mins = seconds / 60L;
        long secs = seconds % 60L;
        if (mins < 60L) {
            return secs == 0L ? mins + "m" : mins + "m " + secs + "s";
        }
        long hours = mins / 60L;
        long remMins = mins % 60L;
        return remMins == 0L ? hours + "h" : hours + "h " + remMins + "m";
    }
}
