package principia;

import industry.optics.Facing;
import industry.optics.OpticalPart;
import industry.optics.OpticalWorld;
import industry.optics.Spectrum;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;

/** 只显示服务端同步的光学网络视图；按钮只发送当前页的行索引和动作。 */
@EventBusSubscriber(modid = Principia.ID, value = Dist.CLIENT)
public final class OpticalScreen extends AbstractContainerScreen<OpticalMenu> {
    private static final int WHITE = 0xffedf6f4, DIM = 0xffa4b9c4, TEAL = 0xff71ece3, BRASS = 0xffffbd66;
    private static final int ROWS = 6, ROW_START = 68, ROW_H = 22;
    private static final String[] TABS = {"总览", "光路", "元件", "断点"};
    private OpticalPanel panel;
    private int tab, page;
    private Button[] tabButtons;
    private Button prev, next, apply, discard;
    private final Button[][] rowButtons = new Button[ROWS][2];
    private final Button[] linkButtons = new Button[ROWS];
    private final Button[] boundaryButtons = new Button[ROWS];

    @SubscribeEvent
    public static void register(RegisterMenuScreensEvent event) {
        event.register(Principia.OPTICAL_MENU.get(), OpticalScreen::new);
    }

    private OpticalScreen(OpticalMenu menu, Inventory inv, Component title) {
        super(menu, inv, title);
        imageWidth = 360;
        imageHeight = 240;
    }

    private void send(int id) {
        if (minecraft != null && minecraft.gameMode != null) {
            minecraft.gameMode.handleInventoryButtonClick(menu.containerId, id);
        }
    }

    private Button button(String label, int x, int y, int width, Runnable action) {
        return addRenderableWidget(Button.builder(Component.literal(label), b -> action.run())
                .bounds(leftPos + x, topPos + y, width, 18).build());
    }

    @Override
    protected void init() {
        super.init();
        panel = OpticalPanel.latest(menu.containerId);
        tabButtons = new Button[TABS.length];
        for (int i = 0; i < TABS.length; i++) {
            int index = i;
            tabButtons[i] = button(TABS[i], 12 + i * 82, 26, 76, () -> {
                tab = index;
                page = 0;
                updateControls();
            });
        }
        prev = button("上一页", 12, 207, 44, () -> {
            if (page > 0) page--;
            updateControls();
        });
        next = button("下一页", 60, 207, 44, () -> {
            if (page + 1 < maxPage()) page++;
            updateControls();
        });
        apply = button("保存应用", 178, 207, 82, () -> send(OpticalMenu.BREAK_APPLY));
        discard = button("放弃", 264, 207, 58, () -> send(OpticalMenu.BREAK_DISCARD));
        for (int i = 0; i < ROWS; i++) {
            int row = i;
            rowButtons[i][0] = addRenderableWidget(Button.builder(Component.literal("调档"),
                    b -> send(OpticalMenu.SETTING + page * ROWS + row))
                    .bounds(leftPos + 286, topPos + ROW_START + i * ROW_H + 2, 32, 18).build());
            rowButtons[i][1] = addRenderableWidget(Button.builder(Component.literal("转向"),
                    b -> send(OpticalMenu.TURN + page * ROWS + row))
                    .bounds(leftPos + 320, topPos + ROW_START + i * ROW_H + 2, 32, 18).build());
            linkButtons[i] = addRenderableWidget(Button.builder(Component.literal("断点"), b -> {
                int linkRow = page * ROWS + row;
                if (panel != null && linkRow < panel.links().size()) {
                    int action = panel.links().get(linkRow).actionIndex();
                    if (action >= 0) send(OpticalMenu.BREAK_STAGE + action);
                }
            }).bounds(leftPos + 286, topPos + ROW_START + i * ROW_H + 2, 66, 18).build());
            boundaryButtons[i] = addRenderableWidget(Button.builder(Component.literal("取消断点"), b -> {
                int boundaryRow = page * ROWS + row;
                if (panel != null && boundaryRow < panel.boundaries().size()) {
                    int action = panel.boundaries().get(boundaryRow).actionIndex();
                    if (action >= 0) send(OpticalMenu.BOUNDARY_STAGE + action);
                }
            }).bounds(leftPos + 286, topPos + ROW_START + i * ROW_H + 2, 66, 18).build());
        }
        updateControls();
    }

    private List<OpticalPanel.Row> endpoints() {
        List<OpticalPanel.Row> result = new ArrayList<>();
        if (panel == null) return result;
        for (OpticalPanel.Row row : panel.rows()) {
            OpticalPart.Kind kind = OpticalPart.Kind.values()[row.kind()];
            if (kind == OpticalPart.Kind.SOURCE || kind == OpticalPart.Kind.ABSORBER
                    || kind == OpticalPart.Kind.PROCESSOR || kind == OpticalPart.Kind.SENSOR) {
                result.add(row);
            }
        }
        return result;
    }

    private int currentSize() {
        if (panel == null) return 0;
        return switch (tab) {
            case 0 -> endpoints().size();
            case 1 -> panel.links().size();
            case 2 -> panel.rows().size();
            default -> panel.boundaries().size();
        };
    }

    private int maxPage() {
        return Math.max(1, (currentSize() + ROWS - 1) / ROWS);
    }

    private static boolean usesTurn(OpticalPart.Kind kind) {
        return kind == OpticalPart.Kind.MIRROR || kind == OpticalPart.Kind.SPLITTER;
    }

    private void updateControls() {
        panel = OpticalPanel.latest(menu.containerId);
        if (panel == null) {
            for (Button[] pair : rowButtons) for (Button b : pair) b.visible = false;
            for (Button b : linkButtons) b.visible = false;
            for (Button b : boundaryButtons) b.visible = false;
            prev.active = false;
            next.active = false;
            apply.active = false;
            discard.active = false;
            apply.setMessage(Component.literal("保存应用"));
            return;
        }
        page = Math.clamp(page, 0, maxPage() - 1);
        prev.active = page > 0;
        next.active = page + 1 < maxPage();
        for (int i = 0; i < ROWS; i++) {
            int index = page * ROWS + i;
            boolean show = tab == 2 && index < panel.rows().size();
            rowButtons[i][0].visible = show;
            rowButtons[i][0].active = show;
            boolean turn = show && usesTurn(OpticalPart.Kind.values()[panel.rows().get(index).kind()]);
            rowButtons[i][1].visible = turn;
            rowButtons[i][1].active = turn;

            boolean showLink = tab == 1 && index < panel.links().size()
                    && panel.links().get(index).actionIndex() >= 0
                    && panel.links().get(index).outcome() == OpticalWorld.Outcome.TRANSMITTED.ordinal();
            linkButtons[i].visible = showLink;
            linkButtons[i].active = showLink;
            if (showLink) {
                OpticalPanel.LinkRow link = panel.links().get(index);
                linkButtons[i].setMessage(Component.literal(link.pending() ? "撤销"
                        : link.breakpoint() ? "取消断点" : "断点"));
            }
            boolean showBoundary = tab == 3 && index < panel.boundaries().size()
                    && panel.boundaries().get(index).actionIndex() >= 0;
            boundaryButtons[i].visible = showBoundary;
            boundaryButtons[i].active = showBoundary;
            if (showBoundary) {
                OpticalPanel.LinkRow boundary = panel.boundaries().get(index);
                boundaryButtons[i].setMessage(Component.literal(
                        boundary.pending() ? "撤销" : "取消断点"));
            }
        }
        int pending = 0;
        for (OpticalPanel.LinkRow link : panel.links()) if (link.pending()) pending++;
        for (OpticalPanel.LinkRow boundary : panel.boundaries()) if (boundary.pending()) pending++;
        apply.active = pending > 0;
        discard.active = pending > 0;
        apply.setMessage(Component.literal(pending > 0 ? "保存应用(" + pending + ")" : "保存应用"));
    }

    @Override
    protected void containerTick() {
        OpticalPanel fresh = OpticalPanel.latest(menu.containerId);
        if (fresh != null) panel = fresh;
        updateControls();
    }

    @Override
    protected void renderBg(GuiGraphics g, float partial, int mouseX, int mouseY) {
        int x = leftPos, y = topPos;
        g.fill(x, y, x + 360, y + 240, 0xff0e171f);
        g.fill(x + 1, y + 1, x + 359, y + 239, 0xff546d78);
        g.fill(x + 2, y + 2, x + 358, y + 238, 0xff1b2a35);
        g.fill(x + 2, y + 2, x + 358, y + 22, 0xff24464d);
        g.fill(x + 2, y + 22, x + 358, y + 24, 0xffc28944);
        g.fill(x + 10, y + 46, x + 350, y + 62, 0xff101d27);
        g.fill(x + 10, y + 198, x + 350, y + 199, 0xff344855);
    }

    private void text(GuiGraphics g, String value, int x, int y, int color, int width) {
        g.drawString(font, font.plainSubstrByWidth(value, width), x, y, color, false);
    }

    private static String stateName(int ordinal) {
        return switch (OpticalWorld.State.values()[ordinal]) {
            case OFF -> "关闭";
            case DARK -> "无光";
            case LIT -> "受光";
            case BELOW_CAPABILITY -> "功率不足";
            case UNSTABLE -> "光路失稳";
        };
    }

    private static String kindName(int ordinal) {
        return OpticalData.kindName(OpticalPart.Kind.values()[ordinal]);
    }

    private static String bandName(int index) {
        return switch (index) {
            case 0 -> "UV";
            case 1 -> "可见";
            case 2 -> "近红外";
            default -> "中红外";
        };
    }

    private static String bands(Spectrum spectrum) {
        StringBuilder builder = new StringBuilder();
        int count = 0;
        for (int i = 0; i < Spectrum.BANDS; i++) {
            if (spectrum.band(i) > 1e-9) {
                if (count++ > 0) builder.append('/');
                builder.append(bandName(i));
            }
        }
        if (count == 0) return "无";
        if (count == Spectrum.BANDS) return "全通";
        return builder.toString();
    }

    private static String direction(int ordinal) {
        if (ordinal < 0 || ordinal >= Facing.values().length) return "—";
        return switch (Facing.values()[ordinal]) {
            case POS_X -> "东(+X)";
            case NEG_X -> "西(-X)";
            case POS_Y -> "上(+Y)";
            case NEG_Y -> "下(-Y)";
            case POS_Z -> "南(+Z)";
            case NEG_Z -> "北(-Z)";
        };
    }

    private static String outcome(int ordinal) {
        return switch (OpticalWorld.Outcome.values()[ordinal]) {
            case TRANSMITTED -> "到达";
            case BLOCKED -> "阻挡";
            case ESCAPED -> "逸出";
        };
    }

    private static String loc(BlockPos pos) {
        return "(" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")";
    }

    private static String property(OpticalPanel.Row row) {
        OpticalPart.Kind kind = OpticalPart.Kind.values()[row.kind()];
        return switch (kind) {
            case SOURCE -> String.format(Locale.ROOT, "档位 %.0f%% · 光谱 %s",
                    row.level() * 100, bands(row.emission()));
            case MIRROR -> String.format(Locale.ROOT, "反射 %.0f%% · 主面 %s · 转向 %s",
                    row.coefficient() * 100, direction(row.face()), direction(row.turn()));
            case SPLITTER -> String.format(Locale.ROOT, "反射 %.0f%% / 透射 %.0f%% · 转向 %s",
                    row.coefficient() * 100, (1 - row.coefficient()) * 100, direction(row.turn()));
            case FILTER -> String.format(Locale.ROOT, "通带 %s · 透射 %.0f%%",
                    bands(row.response()), row.response().total() * 25);
            case LENS -> String.format(Locale.ROOT, "焦距 %.2f m · 透射 %s",
                    row.coefficient(), bands(row.response()));
            case SENSOR -> String.format(Locale.ROOT, "耦合 %s · 每 %d 刻采样",
                    bands(row.response()), row.samplePeriod());
            case ABSORBER -> String.format(Locale.ROOT, "热容 %.0f J/K", row.heatCapacity());
            case PROCESSOR -> String.format(Locale.ROOT, "能力 %s · 门槛 %.0f W / %.0f J",
                    row.capability().isEmpty() ? "—" : row.capability(), row.capPower(), row.capDose());
        };
    }

    private static String secondLine(OpticalPanel.Row row) {
        OpticalPart.Kind kind = OpticalPart.Kind.values()[row.kind()];
        StringBuilder text = new StringBuilder(property(row));
        switch (kind) {
            case SOURCE -> { }
            case ABSORBER -> text.append(String.format(Locale.ROOT, " · 储热 %.1f J · %.2f °C",
                    row.storedJ(), 20 + row.storedJ() / Math.max(1e-9, row.heatCapacity())));
            case SENSOR -> {
                if (row.hasSample()) text.append(String.format(Locale.ROOT, " · 信号 %.2f W @%d 刻",
                        row.samplePower(), row.sampleTick()));
                else text.append(" · 等待采样");
            }
            case PROCESSOR -> text.append(String.format(Locale.ROOT, " · 剂量 %.1f J %s",
                    row.storedJ(), row.ready() ? "· 就绪" : "· 累积中"));
            default -> { }
        }
        if (kind != OpticalPart.Kind.SOURCE) {
            text.append(String.format(Locale.ROOT, " · 光斑 %.3f m", row.spotRadius()));
        }
        return text.toString();
    }

    @Override
    protected void renderLabels(GuiGraphics g, int mouseX, int mouseY) {
        OpticalPanel current = panel;
        String title = "光路网络";
        text(g, title, 12, 8, WHITE, 86);
        if (current == null) {
            text(g, "等待服务端同步…", 12, 70, DIM, 300);
            return;
        }
        text(g, stateName(current.state()), 104, 8,
                current.unstableFlag() ? BRASS : current.state() == OpticalWorld.State.LIT.ordinal() ? TEAL : DIM, 70);
        String count = current.memberCount() + " 元件 · " + current.sourceCount() + " 源 · " + current.sinkCount() + " 输出";
        text(g, count, 350 - font.width(count), 8, DIM, 180);
        String summary = String.format(Locale.ROOT,
                "源%.1f + 界入%.1f → 吸%.1f 挡%.1f 逸%.1f 界出%.1f", current.emitted(),
                current.inflow(), current.absorbed(), current.blocked(), current.escaped(), current.outflow());
        if (current.unstableFlag()) summary += String.format(Locale.ROOT, " 失稳%.1f", current.unstable());
        text(g, summary, 14, 52, current.unstableFlag() ? BRASS : TEAL, 330);

        int start = page * ROWS;
        if (tab == 0) {
            List<OpticalPanel.Row> endpoints = endpoints();
            for (int i = 0; i < ROWS && start + i < endpoints.size(); i++) {
                OpticalPanel.Row row = endpoints.get(start + i);
                int y = ROW_START + i * ROW_H;
                text(g, "[" + kindName(row.kind()) + "] " + loc(row.pos()) + " " + stateName(row.state()),
                        12, y, WHITE, 330);
                text(g, secondLine(row), 12, y + 10, DIM, 330);
            }
            if (endpoints.isEmpty()) text(g, "没有光源或输出端", 12, ROW_START, DIM, 300);
        } else if (tab == 1) {
            for (int i = 0; i < ROWS && start + i < current.links().size(); i++) {
                OpticalPanel.LinkRow link = current.links().get(start + i);
                int y = ROW_START + i * ROW_H;
                String target = link.hit().map(OpticalScreen::loc).orElse("逸出");
                String mark = link.pending()
                        ? (link.breakpoint() ? " [待取消断点]" : " [待设断点]")
                        : link.breakpoint() ? " [断点]" : "";
                text(g, loc(link.from()) + " " + direction(link.direction()) + " → " + target + mark,
                        12, y, link.pending() || link.breakpoint()
                                || outcome(link.outcome()).equals("逸出") ? BRASS : WHITE, 330);
                text(g, String.format(Locale.ROOT, "通量 %.2f W · 距离 %d 格 · %s",
                        link.flux(), link.distance(), outcome(link.outcome())), 12, y + 10, DIM, 330);
            }
            if (current.links().isEmpty()) text(g, "没有光路连接", 12, ROW_START, DIM, 300);
        } else if (tab == 2) {
            for (int i = 0; i < ROWS && start + i < current.rows().size(); i++) {
                OpticalPanel.Row row = current.rows().get(start + i);
                int y = ROW_START + i * ROW_H;
                text(g, "[" + kindName(row.kind()) + "] " + loc(row.pos()) + " " + stateName(row.state())
                        + String.format(Locale.ROOT, "  入%.1f 出%.1f 吸%.1f W",
                        row.incident(), row.outgoing(), row.absorbed()), 12, y, WHITE, 266);
                text(g, secondLine(row), 12, y + 10, DIM, 266);
            }
            if (current.rows().isEmpty()) text(g, "网络为空", 12, ROW_START, DIM, 300);
        } else {
            for (int i = 0; i < ROWS && start + i < current.boundaries().size(); i++) {
                OpticalPanel.LinkRow boundary = current.boundaries().get(start + i);
                int y = ROW_START + i * ROW_H;
                String target = boundary.hit().map(OpticalScreen::loc).orElse("?");
                String mark = boundary.pending() ? " [待取消]" : " [断点]";
                text(g, loc(boundary.from()) + " " + direction(boundary.direction()) + " → " + target + mark,
                        12, y, BRASS, 330);
                text(g, String.format(Locale.ROOT, "通量 %.2f W · 光路边界连接", boundary.flux()),
                        12, y + 10, DIM, 330);
            }
            if (current.boundaries().isEmpty()) text(g, "当前分段没有断点边界", 12, ROW_START, DIM, 300);
        }
        String pageText = (page + 1) + " / " + maxPage();
        text(g, pageText, 108, 212, DIM, 60);
        text(g, "空手右键打开 · 光路页选断点后保存应用 · 元件页调档/转向", 12, 230, BRASS, 336);
    }
}
