package com.vcoins;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.tooltip.TooltipComponent;

import java.util.Locale;

/**
 * Hover price chart embedded in an item tooltip.
 *
 * <p>Rendering cost is bounded and independent of history length: data is reduced to one min/max
 * ink span per pixel column (~150 quads), and that geometry is cached on the history entry until new
 * data, a different range, or a new live price arrives (at most ~1–2 rebuilds per second).
 */
record PriceChartTooltip(PriceHistoryClient.Entry entry, long referencePrice, long currentPrice, boolean longRange)
        implements TooltipComponent {

    static final int MIN_WIDTH = 150;
    static final int HEADER_HEIGHT = 11;
    static final int CHART_HEIGHT = 40;
    static final int FOOTER_HEIGHT = 11;
    static final int BOTTOM_PADDING = 2;

    static final int COLOR_UP = 0xFF55E07A;
    static final int COLOR_DOWN = 0xFFFF5E5E;
    static final int COLOR_FLAT = 0xFFC8C8C8;
    static final int COLOR_TITLE = 0xFFC8A96E;
    static final int COLOR_MUTED = 0xFF8A8A8A;
    static final int COLOR_HINT = 0xFF5E5E5E;
    static final int COLOR_PANEL = 0x66000000;
    static final int COLOR_GRID = 0x16FFFFFF;
    static final int COLOR_REFERENCE = 0x55D4AF37;

    /** Data-dependent chart model, cached on the history entry. */
    static final class Geometry {
        final int version;
        final boolean longRange;
        final long referencePrice;
        final long currentPrice;
        final double[] values;
        final double[] lows;
        final double[] highs;
        final double plotMin;
        final double plotMax;
        final int lineColor;
        final String title;
        final String change;
        final String range;
        // Width- and height-dependent column cache.
        int columnsWidth = -1;
        int columnsHeight = -1;
        int[] lineTop;
        int[] lineBottom;
        int[] areaTop;
        int[] bandTop;
        int[] bandBottom;
        int referenceY = -1;
        final double dataMin;
        final double dataMax;
        final double percentChange;

        private Geometry(int version, boolean longRange, long referencePrice, long currentPrice, double[] values,
                         double[] lows, double[] highs, double dataMin, double dataMax, double plotMin, double plotMax,
                         double percentChange, int lineColor, String title, String change, String range) {
            this.version = version;
            this.longRange = longRange;
            this.referencePrice = referencePrice;
            this.currentPrice = currentPrice;
            this.values = values;
            this.lows = lows;
            this.highs = highs;
            this.dataMin = dataMin;
            this.dataMax = dataMax;
            this.plotMin = plotMin;
            this.plotMax = plotMax;
            this.percentChange = percentChange;
            this.lineColor = lineColor;
            this.title = title;
            this.change = change;
            this.range = range;
        }

        boolean matches(PriceHistoryClient.Entry entry, boolean longRange, long reference, long current) {
            return version == entry.version && this.longRange == longRange
                    && referencePrice == reference && currentPrice == current;
        }

        boolean drawable() {
            return values.length >= 2;
        }

        static Geometry build(PriceHistoryClient.Entry entry, boolean longRange, long reference, long current) {
            char[] source = longRange ? entry.close : entry.live;
            boolean appendLive = !longRange && current > 0L && source.length > 0;
            int n = source.length + (appendLive ? 1 : 0);
            double[] values = new double[n];
            double[] lows = longRange ? new double[n] : null;
            double[] highs = longRange ? new double[n] : null;
            for (int i = 0; i < source.length; i++) {
                values[i] = reference * VMarketHistory.dequantize(source[i]);
                if (longRange) {
                    lows[i] = reference * VMarketHistory.dequantize(entry.low[i]);
                    highs[i] = reference * VMarketHistory.dequantize(entry.high[i]);
                }
            }
            if (appendLive) {
                values[n - 1] = current;
            } else if (longRange && n > 0 && current > 0L) {
                // The open candle's close is the live quote.
                values[n - 1] = current;
                lows[n - 1] = Math.min(lows[n - 1], current);
                highs[n - 1] = Math.max(highs[n - 1], current);
            }

            double dataMin = Double.POSITIVE_INFINITY;
            double dataMax = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                dataMin = Math.min(dataMin, longRange ? lows[i] : values[i]);
                dataMax = Math.max(dataMax, longRange ? highs[i] : values[i]);
            }
            if (n == 0) {
                dataMin = dataMax = Math.max(1, current);
            }
            double spread = dataMax - dataMin;
            double pad = spread < Math.max(1.0, dataMax * 0.002) ? Math.max(1.0, dataMax * 0.01) : spread * 0.08;

            double first = n > 0 ? values[0] : 0.0;
            double last = n > 0 ? values[n - 1] : 0.0;
            double pct = first > 0.0 ? (last / first - 1.0) * 100.0 : 0.0;
            int color = Math.abs(pct) < 0.05 ? COLOR_FLAT : pct > 0 ? COLOR_UP : COLOR_DOWN;
            int interval = longRange ? entry.longIntervalSeconds : entry.liveIntervalSeconds;
            String title = Component.translatable("vcoins.chart.title", formatSpan((long) source.length * interval)).getString();
            String change = n >= 2 ? String.format(Locale.ROOT, "%s%.1f%%", pct > 0 ? "+" : "", pct) : "";
            String range = n >= 2 ? Component.translatable("vcoins.chart.range",
                    compact(Math.round(dataMin)), compact(Math.round(dataMax))).getString() : "";
            return new Geometry(entry.version, longRange, reference, current, values, lows, highs,
                    dataMin, dataMax, Math.max(0.0, dataMin - pad), dataMax + pad, pct, color, title, change, range);
        }

        void layout(int width, int height) {
            if (columnsWidth == width && columnsHeight == height) return;
            columnsWidth = width;
            columnsHeight = height;
            lineTop = new int[width];
            lineBottom = new int[width];
            areaTop = new int[width];
            if (longRange) {
                bandTop = new int[width];
                bandBottom = new int[width];
            }
            int n = values.length;
            double last = n - 1;
            for (int c = 0; c < width; c++) {
                double t0 = c * last / width;
                double t1 = (c + 1) * last / width;
                double a = interpolate(t0);
                double b = interpolate(t1);
                double lo = Math.min(a, b);
                double hi = Math.max(a, b);
                double bandLo = Double.POSITIVE_INFINITY;
                double bandHi = Double.NEGATIVE_INFINITY;
                int from = (int) Math.ceil(t0);
                int to = (int) Math.floor(t1);
                for (int k = from; k <= to && k < n; k++) {
                    lo = Math.min(lo, values[k]);
                    hi = Math.max(hi, values[k]);
                }
                if (longRange) {
                    int bandFrom = Math.max(0, (int) Math.floor(t0));
                    int bandTo = Math.min(n - 1, (int) Math.ceil(t1));
                    for (int k = bandFrom; k <= bandTo; k++) {
                        bandLo = Math.min(bandLo, lows[k]);
                        bandHi = Math.max(bandHi, highs[k]);
                    }
                    bandTop[c] = y(bandHi, height);
                    bandBottom[c] = y(bandLo, height);
                }
                lineTop[c] = y(hi, height);
                lineBottom[c] = y(lo, height);
                areaTop[c] = y(interpolate((t0 + t1) * 0.5), height);
            }
            referenceY = referencePrice >= plotMin && referencePrice <= plotMax ? y(referencePrice, height) : -1;
        }

        private double interpolate(double t) {
            int i = (int) Math.floor(t);
            if (i >= values.length - 1) return values[values.length - 1];
            if (i < 0) return values[0];
            double f = t - i;
            return values[i] + (values[i + 1] - values[i]) * f;
        }

        private int y(double value, int height) {
            double norm = (value - plotMin) / Math.max(1e-9, plotMax - plotMin);
            return Math.clamp((int) Math.round((1.0 - norm) * (height - 1)), 0, height - 1);
        }
    }

    /** Client-side renderer, created per frame by Fabric's tooltip callback; all heavy work is cached. */
    static final class Renderer implements ClientTooltipComponent {
        private final Geometry geometry;
        private final String title;
        private final String status;
        private final String hint;

        Renderer(PriceChartTooltip data) {
            PriceHistoryClient.Entry entry = data.entry();
            Geometry g = null;
            if (entry != null && entry.hasData()) {
                g = entry.geometry;
                if (g == null || !g.matches(entry, data.longRange(), data.referencePrice(), data.currentPrice())) {
                    g = Geometry.build(entry, data.longRange(), data.referencePrice(), data.currentPrice());
                    entry.geometry = g;
                }
            }
            this.geometry = g;
            this.title = g != null ? g.title : Component.translatable("vcoins.chart.title",
                    formatSpan(data.longRange() ? (long) VMarketHistory.LONG_CAPACITY * VMarketHistory.LONG_INTERVAL_SECONDS
                            : (long) VMarketHistory.LIVE_CAPACITY * VMarketHistory.LIVE_INTERVAL_SECONDS)).getString();
            this.status = g == null ? Component.translatable("vcoins.chart.loading").getString()
                    : !g.drawable() ? Component.translatable("vcoins.chart.collecting").getString() : null;
            this.hint = Component.translatable("vcoins.chart.toggle", formatSpan(data.longRange()
                    ? (long) VMarketHistory.LIVE_CAPACITY * VMarketHistory.LIVE_INTERVAL_SECONDS
                    : (long) VMarketHistory.LONG_CAPACITY * VMarketHistory.LONG_INTERVAL_SECONDS)).getString();
        }

        @Override
        public int getHeight(Font font) {
            return HEADER_HEIGHT + CHART_HEIGHT + FOOTER_HEIGHT + BOTTOM_PADDING;
        }

        @Override
        public int getWidth(Font font) {
            String change = geometry != null ? geometry.change : "";
            String range = geometry != null ? geometry.range : "";
            return Math.max(MIN_WIDTH, Math.max(font.width(title) + 8 + font.width(change),
                    font.width(range) + 8 + font.width(hint)));
        }

        @Override
        public void extractImage(Font font, int x, int y, int width, int height, GuiGraphicsExtractor g) {
            g.text(font, title, x, y + 1, COLOR_TITLE, true);
            int chartY = y + HEADER_HEIGHT;
            int bottom = chartY + CHART_HEIGHT;
            g.fill(x, chartY, x + width, bottom, COLOR_PANEL);
            g.fill(x, chartY + CHART_HEIGHT / 2, x + width, chartY + CHART_HEIGHT / 2 + 1, COLOR_GRID);

            if (status != null || geometry == null) {
                String text = status != null ? status : "";
                g.text(font, text, x + (width - font.width(text)) / 2, chartY + (CHART_HEIGHT - 8) / 2, COLOR_MUTED, true);
                g.text(font, hint, x + width - font.width(hint), bottom + 2, COLOR_HINT, false);
                return;
            }

            Geometry geo = geometry;
            geo.layout(width, CHART_HEIGHT);
            g.text(font, geo.change, x + width - font.width(geo.change), y + 1, geo.lineColor, true);

            if (geo.referenceY >= 0) {
                g.fill(x, chartY + geo.referenceY, x + width, chartY + geo.referenceY + 1, COLOR_REFERENCE);
            }
            int rgb = geo.lineColor & 0x00FFFFFF;
            if (geo.longRange) {
                // Candle high/low band, run-length merged to keep quad count low.
                fillRuns(g, x, chartY, CHART_HEIGHT, geo.bandTop, geo.bandBottom, 0x30000000 | rgb);
            }
            fillRuns(g, x, chartY, CHART_HEIGHT, geo.areaTop, null, 0x26000000 | rgb);
            for (int c = 0; c < width; c++) {
                g.fill(x + c, chartY + geo.lineTop[c], x + c + 1, chartY + geo.lineBottom[c] + 1, geo.lineColor);
            }
            int lastY = chartY + geo.areaTop[width - 1];
            g.fill(x + width - 2, lastY - 1, x + width + 1, lastY + 2, 0xFFFFFFFF);

            g.text(font, geo.range, x, bottom + 2, COLOR_MUTED, false);
            g.text(font, hint, x + width - font.width(hint), bottom + 2, COLOR_HINT, false);
        }

        /** Draws vertical spans from top[c] to bottom[c] (or the chart floor), merging equal neighbours. */
        static void fillRuns(GuiGraphicsExtractor g, int x, int chartY, int chartHeight, int[] top, int[] bottomOrNull, int color) {
            int width = top.length;
            int start = 0;
            while (start < width) {
                int t = top[start];
                int b = bottomOrNull != null ? bottomOrNull[start] + 1 : chartHeight;
                int end = start + 1;
                while (end < width && top[end] == t
                        && (bottomOrNull != null ? bottomOrNull[end] + 1 : chartHeight) == b) {
                    end++;
                }
                if (b > t) g.fill(x + start, chartY + t, x + end, chartY + b, color);
                start = end;
            }
        }
    }

    static String formatSpan(long seconds) {
        if (seconds < 120L) return seconds + "s";
        if (seconds < 7_200L) return Math.round(seconds / 60.0) + "m";
        return String.format(Locale.ROOT, "%.0fh", seconds / 3600.0);
    }

    static String compact(long value) {
        if (value < 10_000L) return String.format(Locale.ROOT, "%,d", value);
        if (value < 1_000_000L) return String.format(Locale.ROOT, "%.1fk", value / 1_000.0);
        if (value < 1_000_000_000L) return String.format(Locale.ROOT, "%.2fM", value / 1_000_000.0);
        if (value < 1_000_000_000_000L) return String.format(Locale.ROOT, "%.2fB", value / 1_000_000_000.0);
        return String.format(Locale.ROOT, "%.2fT", value / 1_000_000_000_000.0);
    }
}
