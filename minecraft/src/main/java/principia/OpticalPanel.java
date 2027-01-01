package principia;

import industry.optics.OpticalPart;
import industry.optics.OpticalWorld;
import industry.optics.Spectrum;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** 服务端发给正在看光路面板的玩家的有界网络视图；客户端只读显示。 */
record OpticalPanel(int containerId, BlockPos anchor, int state, int memberCount,
                    int sourceCount, int sinkCount, double emitted, double inflow,
                    double absorbed, double blocked, double escaped, double outflow,
                    double unstable, boolean unstableFlag,
                    List<Row> rows, List<LinkRow> links, List<LinkRow> boundaries) implements CustomPacketPayload {
    record Row(BlockPos pos, int kind, int state, double level, double incident,
               double outgoing, double absorbed, double storedJ, boolean ready,
               boolean hasSample, long sampleTick, double samplePower, double spotRadius,
               double coefficient, int face, int turn, double heatCapacity, int samplePeriod,
               Spectrum emission, Spectrum response, String capability,
               double capPower, double capDose) {}

    record LinkRow(BlockPos from, int direction, Optional<BlockPos> hit, int distance,
                   double flux, int outcome, boolean breakpoint, int actionIndex,
                   boolean pending) {}

    private static final Type<OpticalPanel> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(Principia.ID, "optical_panel"));
    static final int MAX_ROWS = 256;
    static final int MAX_LINKS = 1024;

    static final StreamCodec<FriendlyByteBuf, OpticalPanel> CODEC = StreamCodec.of((buf, panel) -> {
        buf.writeVarInt(panel.containerId);
        buf.writeBlockPos(panel.anchor);
        buf.writeByte(panel.state);
        buf.writeVarInt(panel.memberCount);
        buf.writeVarInt(panel.sourceCount);
        buf.writeVarInt(panel.sinkCount);
        buf.writeDouble(panel.emitted);
        buf.writeDouble(panel.inflow);
        buf.writeDouble(panel.absorbed);
        buf.writeDouble(panel.blocked);
        buf.writeDouble(panel.escaped);
        buf.writeDouble(panel.outflow);
        buf.writeDouble(panel.unstable);
        buf.writeBoolean(panel.unstableFlag);
        buf.writeVarInt(panel.rows.size());
        for (Row row : panel.rows) {
            buf.writeBlockPos(row.pos);
            buf.writeByte(row.kind);
            buf.writeByte(row.state);
            buf.writeDouble(row.level);
            buf.writeDouble(row.incident);
            buf.writeDouble(row.outgoing);
            buf.writeDouble(row.absorbed);
            buf.writeDouble(row.storedJ);
            buf.writeBoolean(row.ready);
            buf.writeBoolean(row.hasSample);
            if (row.hasSample) {
                buf.writeLong(row.sampleTick);
                buf.writeDouble(row.samplePower);
            }
            buf.writeDouble(row.spotRadius);
            buf.writeDouble(row.coefficient);
            buf.writeByte(row.face);
            buf.writeByte(row.turn);
            buf.writeDouble(row.heatCapacity);
            buf.writeVarInt(row.samplePeriod);
            writeSpectrum(buf, row.emission);
            writeSpectrum(buf, row.response);
            buf.writeUtf(row.capability, 64);
            buf.writeDouble(row.capPower);
            buf.writeDouble(row.capDose);
        }
        buf.writeVarInt(panel.links.size());
        for (LinkRow link : panel.links) writeLink(buf, link);
        buf.writeVarInt(panel.boundaries.size());
        for (LinkRow link : panel.boundaries) writeLink(buf, link);
    }, buf -> {
        int container = buf.readVarInt();
        BlockPos anchor = buf.readBlockPos();
        int state = buf.readUnsignedByte();
        int members = buf.readVarInt();
        int sources = buf.readVarInt();
        int sinks = buf.readVarInt();
        double emitted = buf.readDouble();
        double inflow = buf.readDouble();
        double absorbed = buf.readDouble();
        double blocked = buf.readDouble();
        double escaped = buf.readDouble();
        double outflow = buf.readDouble();
        double unstable = buf.readDouble();
        boolean unstableFlag = buf.readBoolean();
        int rowCount = buf.readVarInt();
        if (rowCount < 0 || rowCount > MAX_ROWS) throw new IllegalArgumentException("optics rows");
        List<Row> rows = new ArrayList<>(rowCount);
        for (int i = 0; i < rowCount; i++) {
            BlockPos pos = buf.readBlockPos();
            int kind = buf.readUnsignedByte();
            int status = buf.readUnsignedByte();
            double level = buf.readDouble();
            double incident = buf.readDouble();
            double outgoing = buf.readDouble();
            double absorbedHere = buf.readDouble();
            double stored = buf.readDouble();
            boolean ready = buf.readBoolean();
            boolean hasSample = buf.readBoolean();
            long sampleTick = hasSample ? buf.readLong() : 0;
            double samplePower = hasSample ? buf.readDouble() : 0;
            double spot = buf.readDouble();
            double coefficient = buf.readDouble();
            int face = buf.readByte();
            int turn = buf.readByte();
            double heatCapacity = buf.readDouble();
            int period = buf.readVarInt();
            Spectrum emission = readSpectrum(buf);
            Spectrum response = readSpectrum(buf);
            String capability = buf.readUtf(64);
            double capPower = buf.readDouble();
            double capDose = buf.readDouble();
            rows.add(new Row(pos, kind, status, level, incident, outgoing, absorbedHere,
                    stored, ready, hasSample, sampleTick, samplePower, spot, coefficient,
                    face, turn, heatCapacity, period, emission, response,
                    capability, capPower, capDose));
        }
        int linkCount = buf.readVarInt();
        if (linkCount < 0 || linkCount > MAX_LINKS) throw new IllegalArgumentException("optics links");
        List<LinkRow> links = new ArrayList<>(linkCount);
        for (int i = 0; i < linkCount; i++) links.add(readLink(buf));
        int boundaryCount = buf.readVarInt();
        if (boundaryCount < 0 || boundaryCount > MAX_LINKS) throw new IllegalArgumentException("optics boundaries");
        List<LinkRow> boundaries = new ArrayList<>(boundaryCount);
        for (int i = 0; i < boundaryCount; i++) boundaries.add(readLink(buf));
        return new OpticalPanel(container, anchor, state, members, sources, sinks, emitted,
                inflow, absorbed, blocked, escaped, outflow, unstable, unstableFlag,
                List.copyOf(rows), List.copyOf(links), List.copyOf(boundaries));
    });

    private static void writeLink(FriendlyByteBuf buf, LinkRow link) {
        buf.writeBlockPos(link.from);
        buf.writeByte(link.direction);
        buf.writeNullable(link.hit.orElse(null), (out, pos) -> out.writeBlockPos(pos));
        buf.writeVarInt(link.distance);
        buf.writeDouble(link.flux);
        buf.writeByte(link.outcome);
        buf.writeBoolean(link.breakpoint);
        buf.writeVarInt(link.actionIndex + 1);
        buf.writeBoolean(link.pending);
    }

    private static LinkRow readLink(FriendlyByteBuf buf) {
        BlockPos from = buf.readBlockPos();
        int direction = buf.readUnsignedByte();
        BlockPos hit = buf.readNullable(in -> in.readBlockPos());
        int distance = buf.readVarInt();
        double flux = buf.readDouble();
        int outcome = buf.readUnsignedByte();
        boolean breakpoint = buf.readBoolean();
        int actionIndex = buf.readVarInt() - 1;
        boolean pending = buf.readBoolean();
        return new LinkRow(from, direction, Optional.ofNullable(hit), distance,
                flux, outcome, breakpoint, actionIndex, pending);
    }

    private static void writeSpectrum(FriendlyByteBuf buf, Spectrum spectrum) {
        for (int band = 0; band < Spectrum.BANDS; band++) buf.writeDouble(spectrum.band(band));
    }

    private static Spectrum readSpectrum(FriendlyByteBuf buf) {
        return new Spectrum(buf.readDouble(), buf.readDouble(), buf.readDouble(), buf.readDouble());
    }

    @Override
    public Type<OpticalPanel> type() {
        return TYPE;
    }

    private static volatile OpticalPanel latest;

    static OpticalPanel latest(int containerId) {
        OpticalPanel panel = latest;
        return panel != null && panel.containerId == containerId ? panel : null;
    }

    static void clear(int containerId) {
        OpticalPanel panel = latest;
        if (panel != null && panel.containerId == containerId) latest = null;
    }

    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("2").playToClient(TYPE, CODEC, (panel, ctx) -> latest = panel);
    }

    static OpticalPanel of(int containerId, OpticalWorld world, OpticalWorld.Segment segment,
                           Set<Integer> pendingLinks, Set<Integer> pendingBoundaries) {
        List<Row> rows = new ArrayList<>();
        int sources = 0, sinks = 0;
        for (OpticalWorld.Member member : segment.members()) {
            OpticalPart part = member.part();
            OpticalWorld.Reading reading = member.reading();
            if (part.kind() == OpticalPart.Kind.SOURCE) sources++;
            if (part.kind() == OpticalPart.Kind.ABSORBER
                    || part.kind() == OpticalPart.Kind.PROCESSOR
                    || part.kind() == OpticalPart.Kind.SENSOR) sinks++;
            String capability = part.capability() == null ? "" : part.capability().name();
            double capPower = part.capability() == null ? 0 : part.capability().requiredPowerW();
            double capDose = part.capability() == null ? 0 : part.capability().requiredDoseJ();
            Optional<OpticalWorld.SensorSample> sample = reading.sample();
            rows.add(new Row(OpticalData.block(member.pos()), part.kind().ordinal(),
                    reading.state().ordinal(), member.sourceLevel(),
                    reading.incident().total(), reading.outgoing().total(),
                    reading.absorbed().total(), reading.storedJ(), reading.ready(),
                    sample.isPresent(), sample.map(OpticalWorld.SensorSample::tick).orElse(0L),
                    sample.map(value -> value.measured().total()).orElse(0.0),
                    reading.spotRadiusM(), part.coefficient(),
                    part.face() == null ? -1 : part.face().ordinal(),
                    part.turn() == null ? -1 : part.turn().ordinal(),
                    part.heatCapacityJPerK(), part.samplePeriodTicks(),
                    part.emission(), part.response(), capability, capPower, capDose));
        }
        List<LinkRow> links = new ArrayList<>();
        int linkIndex = 0;
        for (OpticalWorld.Link link : segment.links()) {
            links.add(new LinkRow(OpticalData.block(link.from()), link.direction().ordinal(),
                    link.hit().map(OpticalData::block), link.distance(), link.flux().total(),
                    link.outcome().ordinal(), world.isBreakpoint(link.from(), link.direction()),
                    linkIndex, pendingLinks.contains(linkIndex)));
            linkIndex++;
        }
        List<LinkRow> boundaries = new ArrayList<>();
        int boundaryIndex = 0;
        for (OpticalWorld.Boundary boundary : segment.boundaries()) {
            boundaries.add(new LinkRow(OpticalData.block(boundary.from()), boundary.direction().ordinal(),
                    Optional.of(OpticalData.block(boundary.target())), 0, boundary.flux().total(),
                    OpticalWorld.Outcome.TRANSMITTED.ordinal(), true, boundaryIndex,
                    pendingBoundaries.contains(boundaryIndex)));
            boundaryIndex++;
        }
        int state;
        if (segment.unstable()) state = OpticalWorld.State.UNSTABLE.ordinal();
        else if (segment.balance().emitted().plus(segment.balance().inflow()).total() > 0)
            state = OpticalWorld.State.LIT.ordinal();
        else state = OpticalWorld.State.DARK.ordinal();
        OpticalWorld.SegmentBalance balance = segment.balance();
        return new OpticalPanel(containerId, OpticalData.block(segment.anchor()), state,
                rows.size(), sources, sinks,
                balance.emitted().total(), balance.inflow().total(),
                balance.absorbed().total(), balance.blocked().total(),
                balance.escaped().total(), balance.outflow().total(),
                balance.unstable().total(), segment.unstable(), List.copyOf(rows), List.copyOf(links), List.copyOf(boundaries));
    }
}
