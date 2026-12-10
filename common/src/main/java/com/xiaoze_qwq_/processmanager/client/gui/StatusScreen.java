package com.xiaoze_qwq_.processmanager.client.gui;

import com.xiaoze_qwq_.processmanager.network.StatusDataPacket;
import com.xiaoze_qwq_.processmanager.network.StatusRequestPacket;
import com.xiaoze_qwq_.processmanager.network.StatusUnsubscribePacket;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import dev.architectury.networking.NetworkManager;
import net.minecraft.network.chat.Component;

import java.util.LinkedList;

public class StatusScreen extends Screen {
    private static final int REFRESH_SECONDS = 2;
    private static final int DEFAULT_CHART_MAX_POINTS = 60;
    private final String instanceId;
    private final ChartDataTracker dataTracker;
    private int lastChartMaxPoints = DEFAULT_CHART_MAX_POINTS;

    private String uptime = "N/A";
    private boolean mccRunning = false;
    private double currentCpu = 0;
    private long currentMemory = 0;
    private double currentDownload = 0;
    private double currentUpload = 0;
    private long totalRxMB = 0, totalTxMB = 0;

    private int scrollY = 0;
    private int totalContentHeight;
    private int visibleHeight;
    private static final int CHART_HEIGHT = 100;
    private static final int CHART_MARGIN = 20;
    private static final int CHART_WIDTH = 500;
    private int chartLeft, chartRight;
    private long lastRenderTime = 0, lastRequestTime = 0;

    public StatusScreen(String instanceId) {
        super(Component.translatable("pm.status.window_title"));
        this.instanceId = instanceId;
        this.dataTracker = new ChartDataTracker(lastChartMaxPoints);
    }

    public String getInstanceId() {
        return instanceId;
    }

    @Override
    protected void init() {
        this.addRenderableWidget(Button.builder(Component.translatable("pm.status.close_button"), b -> this.onClose())
                .bounds(this.width - 90, this.height - 25, 80, 20).build());
        requestStatus();
        chartLeft = (this.width - CHART_WIDTH) / 2;
        chartRight = chartLeft + CHART_WIDTH;
        int textHeight = 20 + 15 + 12 + 12 + 20;
        totalContentHeight = textHeight + 4 * (CHART_HEIGHT + CHART_MARGIN);
        visibleHeight = this.height - 25;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY != 0) {
            int maxScroll = Math.max(0, totalContentHeight - visibleHeight);
            this.scrollY -= scrollY * 20;
            this.scrollY = Math.max(0, Math.min(this.scrollY, maxScroll));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public void tick() {
        if (System.currentTimeMillis() - lastRequestTime >= REFRESH_SECONDS * 1000L)
            requestStatus();
    }

    @Override
    public void onClose() {
        if (Minecraft.getInstance().getConnection() != null) {
            NetworkManager.sendToServer(new StatusUnsubscribePacket(instanceId));
        }
        super.onClose();
    }

    private void requestStatus() {
        lastRequestTime = System.currentTimeMillis();
        if (Minecraft.getInstance().getConnection() != null)
            NetworkManager.sendToServer(new StatusRequestPacket(instanceId));
    }

    public void updateStatus(StatusDataPacket data) {
        this.mccRunning = data.mccRunning();
        this.uptime = data.uptime();
        this.currentCpu = data.cpuUsage();
        this.currentMemory = data.memoryMB();
        this.currentDownload = data.downloadSpeedKBps();
        this.currentUpload = data.uploadSpeedKBps();
        this.totalRxMB = data.totalRxMB();
        this.totalTxMB = data.totalTxMB();
        int chartMaxPoints = data.chartMaxPoints();
        if (chartMaxPoints >= 10 && chartMaxPoints != lastChartMaxPoints) {
            lastChartMaxPoints = chartMaxPoints;
            dataTracker.resize(chartMaxPoints);
        } else if (chartMaxPoints < 10 && lastChartMaxPoints != DEFAULT_CHART_MAX_POINTS) {
            lastChartMaxPoints = DEFAULT_CHART_MAX_POINTS;
            dataTracker.resize(DEFAULT_CHART_MAX_POINTS);
        }
        if (mccRunning) dataTracker.addDataPoint(currentDownload, currentUpload, currentCpu, currentMemory);
    }

    @Override
    public void render(GuiGraphics gui, int mouseX, int mouseY, float partialTick) {
        long now = System.currentTimeMillis();
        if (now - lastRenderTime < 50 && lastRenderTime != 0) { /* skip excessive rendering */ }
        lastRenderTime = now;

        this.renderBackground(gui, mouseX, mouseY, partialTick);
        super.render(gui, mouseX, mouseY, partialTick);

        gui.enableScissor(0, 0, this.width, this.height - 25);
        int baseY = 20 - scrollY;

        int leftMargin = 20;
        gui.drawString(this.font, Component.translatable("pm.status.instance", instanceId), leftMargin, baseY, 0xFFFFFF, false);
        baseY += 15;
        gui.drawString(this.font, Component.translatable("pm.status.uptime", uptime), leftMargin, baseY, 0xAAAAAA, false);
        baseY += 12;
        gui.drawString(this.font, Component.translatable("pm.status.total_traffic", totalRxMB, totalTxMB), leftMargin, baseY, 0xAAAAAA, false);
        baseY += 12;
        gui.drawString(this.font, Component.translatable("pm.status.line",
                Component.translatable("pm.status.network_speed").getString(),
                String.format(java.util.Locale.ROOT, "%.1f", currentDownload),
                String.format(java.util.Locale.ROOT, "%.1f", currentUpload),
                Component.translatable("pm.status.cpu").getString(),
                String.format(java.util.Locale.ROOT, "%.1f", currentCpu),
                Component.translatable("pm.status.memory").getString(),
                String.format(java.util.Locale.ROOT, "%.1f", (double) currentMemory)),
                leftMargin, baseY, 0xCCCCCC, false);

        int chartStartY = baseY + 20 + 15 + 12 + 12 + 20;
        drawChart(gui, chartStartY, dataTracker.getDownloadSpeeds(), Component.translatable("pm.status.chart.download").getString(), 0xFF3399FF);
        drawChart(gui, chartStartY + CHART_HEIGHT + CHART_MARGIN, dataTracker.getUploadSpeeds(), Component.translatable("pm.status.chart.upload").getString(), 0xFFFF3333);
        drawChart(gui, chartStartY + 2 * (CHART_HEIGHT + CHART_MARGIN), dataTracker.getCpuUsages(), Component.translatable("pm.status.chart.cpu").getString(), 0xFF33FF33);
        drawChart(gui, chartStartY + 3 * (CHART_HEIGHT + CHART_MARGIN), dataTracker.getMemoryUsages(), Component.translatable("pm.status.chart.memory").getString(), 0xFFFFAA33);

        gui.disableScissor();
        if (totalContentHeight > visibleHeight) {
            int barHeight = Math.max(30, visibleHeight * visibleHeight / totalContentHeight);
            int barY = (int) ((double) scrollY / (totalContentHeight - visibleHeight) * (visibleHeight - barHeight));
            gui.fill(this.width - 8, barY, this.width - 4, barY + barHeight, 0xFF888888);
        }
    }

    private void drawChart(GuiGraphics gui, int chartY, LinkedList<Double> data, String title, int color) {
        if (chartY + CHART_HEIGHT < 0 || chartY > this.height) return;
        int plotTop = chartY + 20, plotBottom = chartY + CHART_HEIGHT - 25;
        int plotLeft = chartLeft + 40, plotRight = chartRight - 20;
        double maxVal = calcMax(data);

        gui.fill(chartLeft, chartY, chartRight, chartY + 1, 0xFFAAAAAA);
        gui.fill(chartLeft, chartY + CHART_HEIGHT - 1, chartRight, chartY + CHART_HEIGHT, 0xFFAAAAAA);
        gui.fill(chartLeft, chartY, chartLeft + 1, chartY + CHART_HEIGHT, 0xFFAAAAAA);
        gui.fill(chartRight - 1, chartY, chartRight, chartY + CHART_HEIGHT, 0xFFAAAAAA);

        gui.fill(plotLeft, plotTop, plotRight, plotBottom, 0xFF2D2D2D);
        for (int i = 0; i <= 4; i++) {
            int y = plotTop + (plotBottom - plotTop) * i / 4;
            gui.fill(plotLeft, y, plotRight, y + 1, 0xFF555555);
        }
        gui.drawString(this.font, title, chartLeft + 5, chartY + 5, 0xFFFFFF, false);
        gui.drawString(this.font, String.format("%.0f", maxVal), plotLeft - 30, plotTop - 4, 0xAAAAAA, false);
        gui.drawString(this.font, "0", plotLeft - 20, plotBottom - 4, 0xAAAAAA, false);
        if (data.size() >= 2) {
            drawPolyline(gui, data, plotLeft, plotRight, plotTop, plotBottom, maxVal, color);
        } else {
            gui.drawString(this.font, Component.translatable("pm.status.chart_loading"), plotLeft + 10, plotTop + 40, 0xFF6666, false);
        }
    }

    private double calcMax(LinkedList<Double> data) {
        if (data.isEmpty()) return 100;
        double max = 0;
        for (double v : data) if (v > max) max = v;
        double ext = max * 1.2;
        int step = ext <= 200 ? 10 : 50;
        return Math.ceil(ext / step) * step;
    }

    private void drawPolyline(GuiGraphics gui, LinkedList<Double> data, int left, int right, int top, int bottom, double max, int color) {
        int n = data.size();
        int prevX = -1, prevY = -1;
        for (int i = 0; i < n; i++) {
            double val = data.get(i);
            int x = left + (right - left) * i / (n - 1);
            int y = bottom - (int) ((val / max) * (bottom - top));
            y = Math.max(top, Math.min(bottom, y));
            if (prevX != -1) drawLine(gui, prevX, prevY, x, y, color);
            gui.fill(x - 1, y - 1, x + 1, y + 1, color);
            prevX = x;
            prevY = y;
        }
    }

    private void drawLine(GuiGraphics gui, int x1, int y1, int x2, int y2, int color) {
        int dx = Math.abs(x2 - x1), dy = Math.abs(y2 - y1);
        int sx = x1 < x2 ? 1 : -1, sy = y1 < y2 ? 1 : -1;
        int err = dx - dy, x = x1, y = y1;
        while (true) {
            gui.fill(x, y, x + 1, y + 1, color);
            if (x == x2 && y == y2) break;
            int e2 = err * 2;
            if (e2 > -dy) { err -= dy; x += sx; }
            if (e2 < dx) { err += dx; y += sy; }
        }
    }
}