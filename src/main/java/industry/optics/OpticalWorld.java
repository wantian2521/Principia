package industry.optics;

import industry.core.Pos;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 光学引擎第一版：格点构件、静态端口、只在结构变化时编译的光路、逐频段稳态求解。
 *
 * <p>引擎只结算“哪个端口收到多少光、去了哪里”，不决定切割或雕刻规则。
 * 构件通过 {@link OpticalPart} 声明输入面、输出面、散射系数和自身能力；
 * 光源档位、吸收热量、工艺剂量与传感器采样保持值保存在本对象的运行时状态中。
 */
public final class OpticalWorld {
    public static final double DT = 1.0 / 20;
    public static final double AMBIENT_C = 20.0;
    public static final int DEFAULT_RANGE = 64;
    private static final double EPS = 1e-12;

    public enum State { OFF, DARK, LIT, BELOW_CAPABILITY, UNSTABLE }

    public record SensorSample(long tick, Spectrum measured) {}

    /** 单个构件的只读读数。absorbed 已包含传感器耦合、滤光/分光损耗和吸收体热量。 */
    public record Reading(State state, Spectrum incident, Spectrum outgoing, Spectrum absorbed,
                          double storedJ, boolean ready, Optional<SensorSample> sample,
                          double spotRadiusM) {}

    /** 整场每刻能量账，逐频段满足 emitted = absorbed + blocked + escaped + unstable。 */
    public record Balance(Spectrum emitted, Spectrum absorbed, Spectrum blocked,
                          Spectrum escaped, Spectrum unstable) {
        public boolean conserved(double tolerance) {
            return emitted.closeTo(absorbed.plus(blocked).plus(escaped).plus(unstable), tolerance);
        }
    }

    public enum Outcome { TRANSMITTED, BLOCKED, ESCAPED }

    /** 一条从源出射面或中间元件出射面出发的传播段，供观测、诊断和后续渲染使用。 */
    public record Beam(Pos from, Facing direction, Optional<Pos> hit, int distance,
                       Spectrum flux, Outcome outcome, double startRadiusM,
                       double endRadiusM, double divergenceRad) {}

    /** 结构连接的一段传播路径；flux 为 0 时表示该结构目前无光。 */
    public record Link(Pos from, Facing direction, Optional<Pos> hit, int distance,
                       Spectrum flux, Outcome outcome) {}

    /** 网络中的一个构件及其当前读数。 */
    public record Member(Pos pos, OpticalPart part, Reading reading, double sourceLevel) {}

    /** 一个结构连通的光学网络；members 按坐标排序，links 包含当前无光的结构路径。 */
    public record Network(Pos anchor, List<Member> members, List<Link> links,
                          Balance balance, boolean unstable) {}

    /** 观察断点跨过的连接。outgoing=true 表示从本段指向外面，false 表示从外面指入本段。 */
    public record Boundary(boolean outgoing, Pos from, Facing direction, Pos target, Spectrum flux) {}

    /** 分段能量账：emitted + inflow = absorbed + blocked + escaped + unstable + outflow。 */
    public record SegmentBalance(Spectrum emitted, Spectrum inflow, Spectrum absorbed,
                                 Spectrum blocked, Spectrum escaped, Spectrum unstable,
                                 Spectrum outflow) {
        public boolean conserved(double tolerance) {
            return emitted.plus(inflow).closeTo(
                    absorbed.plus(blocked).plus(escaped).plus(unstable).plus(outflow), tolerance);
        }
    }

    /** 观察断点切出的网络片段；断点本身不改变求解器结果，只改变展示范围。 */
    public record Segment(Pos anchor, List<Member> members, List<Link> links,
                          List<Boundary> boundaries, SegmentBalance balance, boolean unstable) {}

    private record Envelope(double radius, double divergence) {}
    private record OutKey(Pos pos, Facing face) {}
    private record InKey(Pos pos, Facing face) {}
    private record Edge(int to, int from, Spectrum factor) {}

    private static final class Node {
        final Pos pos;
        final Facing face;
        final OpticalPart part;
        Pos target;
        Facing targetFace;
        boolean accepted;
        int distance;

        Node(Pos pos, Facing face, OpticalPart part) {
            this.pos = pos;
            this.face = face;
            this.part = part;
        }
    }

    private static final class PartState {
        double level = 1;
        double heatJ;
        double doseJ;
        SensorSample sample;
    }

    private final int maxRange;
    private final Pos min, max;
    private final TreeMap<Pos, OpticalPart> parts = new TreeMap<>();
    private Map<Pos, OpticalPart> edits = new LinkedHashMap<>();
    private final Map<Pos, PartState> states = new HashMap<>();
    private List<Node> nodes = List.of();
    private List<Edge> edges = List.of();
    private Map<Pos, Spectrum> incident = Map.of();
    private Map<Pos, Spectrum> outgoing = Map.of();
    private Map<Pos, Spectrum> absorbed = Map.of();
    private Map<Pos, Spectrum> measured = Map.of();
    private Set<Pos> unstable = Set.of();
    private Map<Pos, Double> spots = Map.of();
    private List<Beam> beams = List.of();
    private double[][] nodeFlux = new double[0][];
    private Map<Pos, Pos> componentAnchor = Map.of();
    private Map<Pos, List<Pos>> components = Map.of();
    private final Set<OutKey> breakpoints = new HashSet<>();
    private Balance balance = new Balance(Spectrum.ZERO, Spectrum.ZERO,
            Spectrum.ZERO, Spectrum.ZERO, Spectrum.ZERO);
    private boolean dirty = true;
    private long ticks;

    public OpticalWorld() {
        this(DEFAULT_RANGE);
    }

    public OpticalWorld(int maxRange) {
        this(maxRange, null, null);
    }

    /** 带扫描边界的区域光场；光离开边界即逸出。端点为空表示无边界。 */
    public OpticalWorld(int maxRange, Pos min, Pos max) {
        if (maxRange < 1) throw new IllegalArgumentException("扫描距离须为正");
        if ((min == null) != (max == null)) throw new IllegalArgumentException("边界需要同时给出两端");
        if (min != null && (min.x() > max.x() || min.y() > max.y() || min.z() > max.z())) {
            throw new IllegalArgumentException("边界顺序无效");
        }
        this.maxRange = maxRange;
        this.min = min;
        this.max = max;
    }

    public int maxRange() {
        return maxRange;
    }

    private boolean outside(Pos p) {
        return min != null && (p.x() < min.x() || p.x() > max.x()
                || p.y() < min.y() || p.y() > max.y()
                || p.z() < min.z() || p.z() > max.z());
    }

    public long ticks() {
        return ticks;
    }

    public void place(Pos pos, OpticalPart part) {
        edits.put(Objects.requireNonNull(pos), Objects.requireNonNull(part));
    }

    public void remove(Pos pos) {
        edits.put(Objects.requireNonNull(pos), null);
    }

    /** 已提交构件的只读视图；遍历期间不要提交编辑。 */
    public Map<Pos, OpticalPart> partsView() {
        return Collections.unmodifiableMap(parts);
    }

    public Optional<OpticalPart> part(Pos pos) {
        return Optional.ofNullable(parts.get(pos));
    }

    /** 同一批编辑中同坐标最后一次生效；结构真正变化时才重编译光路。 */
    public void commit() {
        if (edits.isEmpty()) return;
        boolean changed = false;
        for (Map.Entry<Pos, OpticalPart> entry : edits.entrySet()) {
            Pos pos = entry.getKey();
            OpticalPart next = entry.getValue();
            OpticalPart old = next == null ? parts.remove(pos) : parts.put(pos, next);
            if (Objects.equals(old, next)) continue;
            changed = true;
            if (next == null) states.remove(pos);
            else if (!next.equals(old) || !states.containsKey(pos)) states.put(pos, new PartState());
        }
        edits = new LinkedHashMap<>();
        if (changed) {
            compile();
            dirty = true;
        }
    }

    private void compile() {
        List<Node> built = new ArrayList<>();
        Map<OutKey, Integer> index = new HashMap<>();
        for (Map.Entry<Pos, OpticalPart> entry : parts.entrySet()) {
            Pos pos = entry.getKey();
            OpticalPart part = entry.getValue();
            for (Facing facing : part.outputFaces()) {
                OutKey key = new OutKey(pos, facing);
                index.put(key, built.size());
                built.add(new Node(pos, facing, part));
            }
        }
        for (Node node : built) {
            Pos cursor = node.pos;
            for (int step = 1; step <= maxRange; step++) {
                cursor = node.face.step(cursor);
                if (outside(cursor)) {
                    node.distance = step;
                    break;
                }
                OpticalPart hit = parts.get(cursor);
                if (hit != null) {
                    node.target = cursor;
                    node.targetFace = node.face.opposite();
                    node.accepted = hit.acceptsInput(node.targetFace);
                    node.distance = step;
                    break;
                }
            }
            if (node.target == null && node.distance == 0) node.distance = maxRange;
        }

        Set<OutKey> validBreakpoints = new HashSet<>();
        for (Node node : built) {
            if (node.target != null && node.accepted) validBreakpoints.add(new OutKey(node.pos, node.face));
        }
        breakpoints.retainAll(validBreakpoints);

        Map<InKey, List<Integer>> upstream = new HashMap<>();
        for (int i = 0; i < built.size(); i++) {
            Node node = built.get(i);
            if (node.target != null && node.accepted) {
                upstream.computeIfAbsent(new InKey(node.target, node.targetFace),
                        key -> new ArrayList<>()).add(i);
            }
        }
        List<Edge> builtEdges = new ArrayList<>();
        for (Map.Entry<Pos, OpticalPart> entry : parts.entrySet()) {
            Pos pos = entry.getKey();
            for (OpticalPart.Link link : entry.getValue().links()) {
                Integer to = index.get(new OutKey(pos, link.out()));
                if (to == null) throw new IllegalStateException("缺少出射通道: " + pos + " " + link.out());
                List<Integer> sources = upstream.get(new InKey(pos, link.in()));
                if (sources == null) continue;
                for (int source : sources) builtEdges.add(new Edge(to, source, link.factor()));
            }
        }
        // 结构连通分量：只要端口被接受，两个构件就在同一个网络里，与当前是否有光无关。
        List<Pos> positions = new ArrayList<>(parts.keySet());
        int[] parent = new int[positions.size()];
        Map<Pos, Integer> indexOf = new HashMap<>();
        for (int i = 0; i < positions.size(); i++) {
            parent[i] = i;
            indexOf.put(positions.get(i), i);
        }
        for (Node node : built) {
            if (node.target != null && node.accepted) {
                union(parent, indexOf.get(node.pos), indexOf.get(node.target));
            }
        }
        Map<Integer, List<Pos>> grouped = new LinkedHashMap<>();
        for (int i = 0; i < positions.size(); i++) {
            grouped.computeIfAbsent(find(parent, i), key -> new ArrayList<>()).add(positions.get(i));
        }
        Map<Pos, Pos> nextAnchors = new HashMap<>();
        Map<Pos, List<Pos>> nextComponents = new HashMap<>();
        for (List<Pos> members : grouped.values()) {
            Pos anchor = members.get(0);
            for (Pos member : members) nextAnchors.put(member, anchor);
            nextComponents.put(anchor, List.copyOf(members));
        }
        componentAnchor = Map.copyOf(nextAnchors);
        components = Map.copyOf(nextComponents);
        nodeFlux = new double[0][];
        nodes = List.copyOf(built);
        edges = List.copyOf(builtEdges);
        incident = Map.of();
        outgoing = Map.of();
        absorbed = Map.of();
        measured = Map.of();
        unstable = Set.of();
        spots = Map.of();
        beams = List.of();
        balance = new Balance(Spectrum.ZERO, Spectrum.ZERO,
                Spectrum.ZERO, Spectrum.ZERO, Spectrum.ZERO);
    }

    /** 设置光源档位，0 关闭，1 满档。只重解，不需要重新编译端口。 */
    public boolean setSourceLevel(Pos pos, double level) {
        commit();
        OpticalPart part = parts.get(pos);
        if (part == null || part.kind() != OpticalPart.Kind.SOURCE) return false;
        if (!Double.isFinite(level) || level < 0 || level > 1) {
            throw new IllegalArgumentException("光源档位须在 [0,1] 内");
        }
        PartState state = states.get(pos);
        if (state.level != level) {
            state.level = level;
            dirty = true;
        }
        return true;
    }

    public double sourceLevel(Pos pos) {
        OpticalPart part = parts.get(pos);
        PartState state = states.get(pos);
        if (part == null || part.kind() != OpticalPart.Kind.SOURCE || state == null) return 0;
        return state.level;
    }

    /** 每刻固定顺序：提交编辑、必要时求解稳态光路、推进能量/剂量、按周期采样。 */
    public void tick() {
        commit();
        if (dirty) {
            solve();
            dirty = false;
        }
        ticks++;
        for (Map.Entry<Pos, OpticalPart> entry : parts.entrySet()) {
            Pos pos = entry.getKey();
            OpticalPart part = entry.getValue();
            PartState state = states.get(pos);
            Spectrum deposited = absorbed.getOrDefault(pos, Spectrum.ZERO);
            double power = deposited.total();
            switch (part.kind()) {
                case ABSORBER -> state.heatJ += power * DT;
                case PROCESSOR -> {
                    if (power + EPS >= part.capability().requiredPowerW()) state.doseJ += power * DT;
                }
                case SENSOR -> {
                    if (state.sample == null || ticks - state.sample.tick() >= part.samplePeriodTicks()) {
                        state.sample = new SensorSample(ticks,
                                measured.getOrDefault(pos, Spectrum.ZERO));
                    }
                }
                default -> { }
            }
        }
    }

    private void solve() {
        int count = nodes.size();
        double[][] flux = new double[count][Spectrum.BANDS];
        Spectrum[] injection = new Spectrum[count];
        Spectrum emitted = Spectrum.ZERO;
        for (int i = 0; i < count; i++) {
            Node node = nodes.get(i);
            if (node.part.kind() == OpticalPart.Kind.SOURCE) {
                PartState state = states.get(node.pos);
                Spectrum out = node.part.emission().times(state.level);
                injection[i] = out;
                emitted = emitted.plus(out);
            }
        }

        int[] parent = new int[count];
        for (int i = 0; i < count; i++) parent[i] = i;
        for (Edge edge : edges) union(parent, edge.from(), edge.to());
        Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            groups.computeIfAbsent(find(parent, i), key -> new ArrayList<>()).add(i);
        }

        Set<Pos> nextUnstable = new HashSet<>();
        Spectrum unstableLoss = Spectrum.ZERO;
        for (List<Integer> group : groups.values()) {
            boolean hasInjection = false;
            for (int g : group) {
                if (injection[g] != null && injection[g].total() > 0) {
                    hasInjection = true;
                    break;
                }
            }
            if (!hasInjection) continue;

            int size = group.size();
            Map<Integer, Integer> local = new HashMap<>();
            for (int i = 0; i < size; i++) local.put(group.get(i), i);
            double[][] componentFlux = new double[size][Spectrum.BANDS];
            boolean bad = false;
            for (int band = 0; band < Spectrum.BANDS && !bad; band++) {
                double[][] matrix = new double[size][size];
                for (int i = 0; i < size; i++) matrix[i][i] = 1;
                double[] rhs = new double[size];
                for (Edge edge : edges) {
                    Integer to = local.get(edge.to());
                    Integer from = local.get(edge.from());
                    if (to == null || from == null) continue;
                    double coefficient = edge.factor().band(band);
                    if (coefficient != 0) matrix[to][from] -= coefficient;
                }
                boolean any = false;
                for (int i = 0; i < size; i++) {
                    Spectrum in = injection[group.get(i)];
                    if (in != null) rhs[i] = in.band(band);
                    if (rhs[i] != 0) any = true;
                }
                if (!any) continue;
                double[] answer = solveLinear(matrix, rhs);
                if (answer == null) {
                    bad = true;
                    break;
                }
                for (int i = 0; i < size; i++) {
                    double value = answer[i];
                    if (!Double.isFinite(value)) {
                        bad = true;
                        break;
                    }
                    componentFlux[i][band] = Math.max(0, value);
                }
            }
            if (bad) {
                for (int g : group) {
                    nextUnstable.add(nodes.get(g).pos);
                    if (injection[g] != null) unstableLoss = unstableLoss.plus(injection[g]);
                }
            } else {
                for (int i = 0; i < size; i++) {
                    int g = group.get(i);
                    flux[g] = componentFlux[i];
                }
            }
        }

        Map<Pos, double[][]> incoming = new HashMap<>();
        for (Pos pos : parts.keySet()) incoming.put(pos, new double[Facing.values().length][Spectrum.BANDS]);
        Spectrum blocked = Spectrum.ZERO;
        Spectrum escaped = Spectrum.ZERO;
        for (int i = 0; i < count; i++) {
            Node node = nodes.get(i);
            Spectrum fluxOnNode = spectrum(flux[i]);
            if (node.target == null) {
                escaped = escaped.plus(fluxOnNode);
            } else if (!node.accepted) {
                blocked = blocked.plus(fluxOnNode);
            } else {
                double[][] destination = incoming.get(node.target);
                for (int band = 0; band < Spectrum.BANDS; band++) {
                    destination[node.targetFace.ordinal()][band] += flux[i][band];
                }
            }
        }

        Map<Pos, Spectrum> nextIncident = new HashMap<>();
        Map<Pos, Spectrum> nextOutgoing = new HashMap<>();
        Map<Pos, Spectrum> nextAbsorbed = new HashMap<>();
        Map<Pos, Spectrum> nextMeasured = new HashMap<>();
        Spectrum absorbedTotal = Spectrum.ZERO;
        for (Map.Entry<Pos, OpticalPart> entry : parts.entrySet()) {
            Pos pos = entry.getKey();
            OpticalPart part = entry.getValue();
            Spectrum inTotal = Spectrum.ZERO;
            Spectrum absorbedHere = Spectrum.ZERO;
            Spectrum measuredHere = Spectrum.ZERO;
            for (Facing face : part.inputFaces()) {
                Spectrum in = spectrum(incoming.get(pos)[face.ordinal()]);
                inTotal = inTotal.plus(in);
                absorbedHere = absorbedHere.plus(in.hadamard(part.lossFactor(face)));
                if (part.kind() == OpticalPart.Kind.SENSOR) {
                    // 探头报告入射光本身；response 只表示它探测时截走损耗的比例。
                    measuredHere = measuredHere.plus(in);
                }
            }
            nextIncident.put(pos, inTotal);
            nextAbsorbed.put(pos, absorbedHere);
            nextMeasured.put(pos, measuredHere);
            absorbedTotal = absorbedTotal.plus(absorbedHere);
        }
        for (int i = 0; i < count; i++) {
            Node node = nodes.get(i);
            nextOutgoing.merge(node.pos, spectrum(flux[i]), Spectrum::plus);
        }

        Envelope[] envelopes = envelopes(flux);
        List<Beam> builtBeams = new ArrayList<>();
        Map<Pos, Double> nextSpots = new HashMap<>();
        Map<Pos, Double> spotFlux = new HashMap<>();
        for (int i = 0; i < count; i++) {
            Node node = nodes.get(i);
            Spectrum fluxOnNode = spectrum(flux[i]);
            if (fluxOnNode.isZero()) continue;
            Envelope envelope = envelopes[i];
            if (envelope == null) continue;
            double endRadius = Math.abs(envelope.radius + envelope.divergence * node.distance);
            Outcome outcome = node.target == null ? Outcome.ESCAPED
                    : node.accepted ? Outcome.TRANSMITTED : Outcome.BLOCKED;
            builtBeams.add(new Beam(node.pos, node.face,
                    Optional.ofNullable(node.target), node.distance, fluxOnNode, outcome,
                    Math.abs(envelope.radius), endRadius, envelope.divergence));
            if (node.target != null && node.accepted) {
                double total = fluxOnNode.total();
                if (total > spotFlux.getOrDefault(node.target, -1.0)) {
                    spotFlux.put(node.target, total);
                    nextSpots.put(node.target, endRadius);
                }
            }
        }

        Set<Pos> unstableAnchors = new HashSet<>();
        for (Pos p : nextUnstable) {
            Pos anchor = componentAnchor.get(p);
            if (anchor != null) unstableAnchors.add(anchor);
        }
        for (Map.Entry<Pos, Pos> entry : componentAnchor.entrySet()) {
            if (unstableAnchors.contains(entry.getValue())) nextUnstable.add(entry.getKey());
        }
        nodeFlux = flux;
        incident = Map.copyOf(nextIncident);
        outgoing = Map.copyOf(nextOutgoing);
        absorbed = Map.copyOf(nextAbsorbed);
        measured = Map.copyOf(nextMeasured);
        unstable = Set.copyOf(nextUnstable);
        spots = Map.copyOf(nextSpots);
        beams = List.copyOf(builtBeams);
        balance = new Balance(emitted, absorbedTotal, blocked, escaped, unstableLoss);
    }

    /**
     * 近轴包络：每个出射节点取通量贡献最大的上游，沿传播距离推进半宽与发散角，
     * 透镜处使用薄透镜关系 θ_out = θ_in - r/f。环路按有限次迭代取最后结果。
     */
    private Envelope[] envelopes(double[][] flux) {
        int count = nodes.size();
        Envelope[] result = new Envelope[count];
        for (int i = 0; i < count; i++) {
            Node node = nodes.get(i);
            if (node.part.kind() == OpticalPart.Kind.SOURCE) {
                result[i] = new Envelope(node.part.beamRadiusM(), 0);
            }
        }
        List<List<Integer>> byTo = new ArrayList<>();
        for (int i = 0; i < count; i++) byTo.add(new ArrayList<>());
        for (int e = 0; e < edges.size(); e++) byTo.get(edges.get(e).to()).add(e);
        int limit = Math.max(8, Math.min(256, count + 8));
        for (int iteration = 0; iteration < limit; iteration++) {
            boolean changed = false;
            for (int i = 0; i < count; i++) {
                Node node = nodes.get(i);
                if (node.part.kind() == OpticalPart.Kind.SOURCE) continue;
                Envelope best = null;
                double bestContribution = 0;
                for (int edgeIndex : byTo.get(i)) {
                    Edge edge = edges.get(edgeIndex);
                    Envelope upstream = result[edge.from()];
                    if (upstream == null) continue;
                    double contribution = spectrum(flux[edge.from()]).hadamard(edge.factor()).total();
                    if (contribution <= bestContribution) continue;
                    Node previous = nodes.get(edge.from());
                    double distance = previous.target == null ? 0 : previous.distance;
                    double radius = upstream.radius + upstream.divergence * distance;
                    double divergence = upstream.divergence;
                    if (node.part.kind() == OpticalPart.Kind.LENS) {
                        divergence -= radius / node.part.coefficient();
                    }
                    best = new Envelope(radius, divergence);
                    bestContribution = contribution;
                }
                if (best != null && (result[i] == null
                        || Math.abs(result[i].radius - best.radius) > 1e-12
                        || Math.abs(result[i].divergence - best.divergence) > 1e-12)) {
                    result[i] = best;
                    changed = true;
                }
            }
            if (!changed) break;
        }
        return result;
    }

    private static double[] solveLinear(double[][] matrix, double[] rhs) {
        int n = rhs.length;
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int row = col + 1; row < n; row++) {
                if (Math.abs(matrix[row][col]) > Math.abs(matrix[pivot][col])) pivot = row;
            }
            if (Math.abs(matrix[pivot][col]) < EPS) return null;
            if (pivot != col) {
                double[] swapRow = matrix[pivot];
                matrix[pivot] = matrix[col];
                matrix[col] = swapRow;
                double swapValue = rhs[pivot];
                rhs[pivot] = rhs[col];
                rhs[col] = swapValue;
            }
            double diagonal = matrix[col][col];
            for (int row = col + 1; row < n; row++) {
                double factor = matrix[row][col] / diagonal;
                if (factor == 0) continue;
                for (int k = col; k < n; k++) matrix[row][k] -= factor * matrix[col][k];
                rhs[row] -= factor * rhs[col];
            }
        }
        double[] answer = new double[n];
        for (int row = n - 1; row >= 0; row--) {
            double value = rhs[row];
            for (int col = row + 1; col < n; col++) value -= matrix[row][col] * answer[col];
            answer[row] = value / matrix[row][row];
        }
        return answer;
    }

    private static int find(int[] parent, int value) {
        int root = value;
        while (parent[root] != root) root = parent[root];
        while (parent[value] != value) {
            int next = parent[value];
            parent[value] = root;
            value = next;
        }
        return root;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra != rb) parent[ra] = rb;
    }

    private static Spectrum spectrum(double[] bands) {
        return new Spectrum(bands[0], bands[1], bands[2], bands[3]);
    }

    public Optional<Reading> read(Pos pos) {
        OpticalPart part = parts.get(pos);
        if (part == null) return Optional.empty();
        PartState state = states.get(pos);
        Spectrum in = incident.getOrDefault(pos, Spectrum.ZERO);
        Spectrum out = outgoing.getOrDefault(pos, Spectrum.ZERO);
        Spectrum lost = absorbed.getOrDefault(pos, Spectrum.ZERO);
        State status;
        if (unstable.contains(pos)) status = State.UNSTABLE;
        else if (part.kind() == OpticalPart.Kind.SOURCE) {
            status = state.level == 0 ? State.OFF : State.LIT;
        } else if (in.total() <= 0) status = State.DARK;
        else if (part.kind() == OpticalPart.Kind.PROCESSOR
                && in.total() + EPS < part.capability().requiredPowerW()) {
            status = State.BELOW_CAPABILITY;
        } else status = State.LIT;
        double stored = switch (part.kind()) {
            case ABSORBER -> state.heatJ;
            case PROCESSOR -> state.doseJ;
            default -> 0;
        };
        boolean ready = part.kind() == OpticalPart.Kind.PROCESSOR
                && state.doseJ + EPS >= part.capability().requiredDoseJ();
        Optional<SensorSample> sample = part.kind() == OpticalPart.Kind.SENSOR
                ? Optional.ofNullable(state.sample) : Optional.empty();
        return Optional.of(new Reading(status, in, out, lost, stored, ready, sample,
                spots.getOrDefault(pos, 0.0)));
    }

    /** 观察断点标记在“某构件的某个出射面”对应的连接上；只影响展示，不影响求解。 */
    public boolean isBreakpoint(Pos pos, Facing face) {
        return breakpoints.contains(new OutKey(pos, face));
    }

    /** 设置或取消观察断点；必须指向一条当前有效且被目标接受的连接。 */
    public boolean setBreakpoint(Pos pos, Facing face, boolean enabled) {
        commit();
        boolean valid = false;
        for (Node node : nodes) {
            if (node.pos.equals(pos) && node.face == face && node.target != null && node.accepted) {
                valid = true;
                break;
            }
        }
        if (!valid) return false;
        if (enabled) breakpoints.add(new OutKey(pos, face));
        else breakpoints.remove(new OutKey(pos, face));
        return true;
    }

    public int breakpointCount() {
        return breakpoints.size();
    }

    /**
     * 返回 seed 所在的观察段：沿结构连接遍历，但不跨过观察断点。
     * 物理求解仍按完整连通分量进行；段内能量账包含跨断点的边界流入/流出。
     */
    public Optional<Segment> segmentAt(Pos seed) {
        if (!parts.containsKey(seed)) return Optional.empty();
        Map<Pos, List<Pos>> adjacency = new HashMap<>();
        for (Node node : nodes) {
            if (node.target == null || !node.accepted) continue;
            if (breakpoints.contains(new OutKey(node.pos, node.face))) continue;
            adjacency.computeIfAbsent(node.pos, key -> new ArrayList<>()).add(node.target);
            adjacency.computeIfAbsent(node.target, key -> new ArrayList<>()).add(node.pos);
        }
        TreeSet<Pos> visited = new TreeSet<>();
        ArrayDeque<Pos> queue = new ArrayDeque<>();
        visited.add(seed);
        queue.add(seed);
        while (!queue.isEmpty()) {
            Pos current = queue.removeFirst();
            for (Pos next : adjacency.getOrDefault(current, List.of())) {
                if (visited.add(next)) queue.add(next);
            }
        }
        List<Member> members = new ArrayList<>();
        Spectrum emitted = Spectrum.ZERO;
        Spectrum absorbedTotal = Spectrum.ZERO;
        boolean componentUnstable = false;
        for (Pos pos : visited) {
            OpticalPart part = parts.get(pos);
            Reading reading = read(pos).orElseThrow();
            double level = part.kind() == OpticalPart.Kind.SOURCE ? sourceLevel(pos) : 0;
            members.add(new Member(pos, part, reading, level));
            if (part.kind() == OpticalPart.Kind.SOURCE) emitted = emitted.plus(part.emission().times(level));
            absorbedTotal = absorbedTotal.plus(reading.absorbed());
            if (unstable.contains(pos)) componentUnstable = true;
        }
        List<Link> links = new ArrayList<>();
        List<Boundary> boundaries = new ArrayList<>();
        Spectrum blocked = Spectrum.ZERO;
        Spectrum escaped = Spectrum.ZERO;
        Spectrum outflow = Spectrum.ZERO;
        Spectrum inflow = Spectrum.ZERO;
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get(i);
            boolean fromInside = visited.contains(node.pos);
            boolean accepted = node.target != null && node.accepted;
            boolean toInside = accepted && visited.contains(node.target);
            Spectrum flux = i < nodeFlux.length ? spectrum(nodeFlux[i]) : Spectrum.ZERO;
            boolean broken = breakpoints.contains(new OutKey(node.pos, node.face));
            if (fromInside) {
                Outcome outcome = node.target == null ? Outcome.ESCAPED
                        : node.accepted ? Outcome.TRANSMITTED : Outcome.BLOCKED;
                if (outcome == Outcome.TRANSMITTED && broken && !toInside) {
                    // 跨观察断点的连接只计入边界，不放进当前段内部光路。
                    outflow = outflow.plus(flux);
                    boundaries.add(new Boundary(true, node.pos, node.face, node.target, flux));
                } else {
                    links.add(new Link(node.pos, node.face, Optional.ofNullable(node.target),
                            node.distance, flux, outcome));
                    if (outcome == Outcome.BLOCKED) blocked = blocked.plus(flux);
                    else if (outcome == Outcome.ESCAPED) escaped = escaped.plus(flux);
                }
            } else if (accepted && toInside && broken) {
                inflow = inflow.plus(flux);
                boundaries.add(new Boundary(false, node.pos, node.face, node.target, flux));
            }
        }
        Spectrum unstableLoss = componentUnstable ? emitted : Spectrum.ZERO;
        SegmentBalance balance = new SegmentBalance(emitted, inflow, absorbedTotal,
                blocked, escaped, unstableLoss, outflow);
        return Optional.of(new Segment(visited.first(), List.copyOf(members), List.copyOf(links),
                List.copyOf(boundaries), balance, componentUnstable));
    }

    /** 返回位置所在的整个结构连通网络；孤立的光学构件也是一个只有自己的网络。 */
    public Optional<Network> networkAt(Pos pos) {
        Pos anchor = componentAnchor.get(pos);
        if (anchor == null) return Optional.empty();
        List<Pos> positions = components.getOrDefault(anchor, List.of(pos));
        List<Member> members = new ArrayList<>();
        Spectrum emitted = Spectrum.ZERO;
        Spectrum absorbed = Spectrum.ZERO;
        boolean componentUnstable = false;
        for (Pos member : positions) {
            OpticalPart part = parts.get(member);
            Reading reading = read(member).orElseThrow();
            double level = part.kind() == OpticalPart.Kind.SOURCE ? sourceLevel(member) : 0;
            members.add(new Member(member, part, reading, level));
            if (part.kind() == OpticalPart.Kind.SOURCE) emitted = emitted.plus(part.emission().times(level));
            absorbed = absorbed.plus(reading.absorbed());
            if (unstable.contains(member)) componentUnstable = true;
        }
        List<Link> links = new ArrayList<>();
        Spectrum blocked = Spectrum.ZERO;
        Spectrum escaped = Spectrum.ZERO;
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get(i);
            if (!anchor.equals(componentAnchor.get(node.pos))) continue;
            Outcome outcome = node.target == null ? Outcome.ESCAPED
                    : node.accepted ? Outcome.TRANSMITTED : Outcome.BLOCKED;
            Spectrum flux = i < nodeFlux.length ? spectrum(nodeFlux[i]) : Spectrum.ZERO;
            links.add(new Link(node.pos, node.face, Optional.ofNullable(node.target),
                    node.distance, flux, outcome));
            if (outcome == Outcome.BLOCKED) blocked = blocked.plus(flux);
            if (outcome == Outcome.ESCAPED) escaped = escaped.plus(flux);
        }
        Spectrum unstableLoss = componentUnstable ? emitted : Spectrum.ZERO;
        Balance balance = new Balance(emitted, absorbed, blocked, escaped, unstableLoss);
        return Optional.of(new Network(anchor, List.copyOf(members), List.copyOf(links),
                balance, componentUnstable));
    }

    /** 吸收体积热容量换得的温升；只对吸收体有意义，其他构件返回 NaN。 */
    public double temperatureC(Pos pos) {
        OpticalPart part = parts.get(pos);
        PartState state = states.get(pos);
        if (part == null || state == null || part.kind() != OpticalPart.Kind.ABSORBER) {
            return Double.NaN;
        }
        return AMBIENT_C + state.heatJ / part.heatCapacityJPerK();
    }

    public Balance balance() {
        return balance;
    }

    public List<Beam> beams() {
        return beams;
    }

    public boolean unstable(Pos pos) {
        return unstable.contains(pos);
    }

    /** 存档是明确提交点，不推进时间。读档后按结构重建光路并恢复运行时状态。 */
    public byte[] snapshot() throws IOException {
        commit();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(0x4F505443);
            out.writeInt(2);
            out.writeInt(maxRange);
            out.writeBoolean(min != null);
            if (min != null) {
                writePos(out, min);
                writePos(out, max);
            }
            out.writeLong(ticks);
            out.writeInt(parts.size());
            for (Map.Entry<Pos, OpticalPart> entry : parts.entrySet()) {
                writePos(out, entry.getKey());
                writePart(out, entry.getValue());
            }
            for (Map.Entry<Pos, OpticalPart> entry : parts.entrySet()) {
                writePos(out, entry.getKey());
                writePart(out, entry.getValue());
                PartState state = states.get(entry.getKey());
                out.writeDouble(state.level);
                out.writeDouble(state.heatJ);
                out.writeDouble(state.doseJ);
                out.writeBoolean(state.sample != null);
                if (state.sample != null) {
                    out.writeLong(state.sample.tick());
                    writeSpectrum(out, state.sample.measured());
                }
            }
            out.writeInt(breakpoints.size());
            for (OutKey key : breakpoints) {
                writePos(out, key.pos());
                out.writeUTF(key.face().name());
            }
        }
        byte[] data = bytes.toByteArray();
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(data);
        ByteArrayOutputStream result = new ByteArrayOutputStream(data.length + 4);
        result.writeBytes(data);
        try (DataOutputStream out = new DataOutputStream(result)) {
            out.writeInt((int) crc.getValue());
        }
        return result.toByteArray();
    }

    public static OpticalWorld restore(byte[] data) throws IOException {
        if (data.length < 16) throw new IOException("Incomplete optical snapshot");
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(data, 0, data.length - 4);
        int stored = new DataInputStream(new ByteArrayInputStream(data, data.length - 4, 4)).readInt();
        if (stored != (int) crc.getValue()) throw new IOException("Optical checksum mismatch");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data, 0, data.length - 4))) {
            if (in.readInt() != 0x4F505443) throw new IOException("Unknown optical format");
            int version = in.readInt();
            if (version != 1 && version != 2) throw new IOException("Unknown optical format");
            int range = in.readInt();
            Pos min = null, max = null;
            if (in.readBoolean()) {
                min = readPos(in);
                max = readPos(in);
            }
            OpticalWorld world = new OpticalWorld(range, min, max);
            world.ticks = in.readLong();
            int size = in.readInt();
            if (size < 0) throw new IOException("Invalid part count");
            for (int i = 0; i < size; i++) {
                Pos pos = readPos(in);
                OpticalPart part = readPart(in);
                world.place(pos, part);
            }
            world.commit();
            if (world.parts.size() != size) throw new IOException("Duplicate position");
            for (int i = 0; i < size; i++) {
                Pos pos = readPos(in);
                OpticalPart part = readPart(in);
                if (!Objects.equals(part, world.parts.get(pos))) throw new IOException("Part mismatch");
                PartState state = world.states.get(pos);
                state.level = in.readDouble();
                state.heatJ = in.readDouble();
                state.doseJ = in.readDouble();
                if (in.readBoolean()) {
                    long tick = in.readLong();
                    Spectrum measured = readSpectrum(in);
                    if (tick < 0 || tick > world.ticks) throw new IOException("Invalid sample tick");
                    state.sample = new SensorSample(tick, measured);
                }
            }
            if (version >= 2) {
                int breakCount = in.readInt();
                if (breakCount < 0) throw new IOException("Invalid breakpoint count");
                for (int i = 0; i < breakCount; i++) {
                    Pos pos = readPos(in);
                    Facing face = Facing.valueOf(in.readUTF());
                    if (!world.setBreakpoint(pos, face, true)) throw new IOException("Invalid breakpoint");
                }
            }
            if (in.read() != -1) throw new IOException("Unexpected trailing data");
            world.solve();
            world.dirty = false;
            return world;
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid optical data", failure);
        }
    }

    public void save(Path path) throws IOException {
        Path target = path.toAbsolutePath();
        Path temp = Files.createTempFile(target.getParent(), "principia-optics-", ".tmp");
        try {
            Files.write(temp, snapshot());
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public static OpticalWorld load(Path path) throws IOException {
        return restore(Files.readAllBytes(path));
    }

    private static void writePos(DataOutputStream out, Pos pos) throws IOException {
        out.writeInt(pos.x());
        out.writeInt(pos.y());
        out.writeInt(pos.z());
    }

    private static Pos readPos(DataInputStream in) throws IOException {
        return new Pos(in.readInt(), in.readInt(), in.readInt());
    }

    private static void writeSpectrum(DataOutputStream out, Spectrum value) throws IOException {
        for (int band = 0; band < Spectrum.BANDS; band++) out.writeDouble(value.band(band));
    }

    private static Spectrum readSpectrum(DataInputStream in) throws IOException {
        return new Spectrum(in.readDouble(), in.readDouble(), in.readDouble(), in.readDouble());
    }

    private static void writePart(DataOutputStream out, OpticalPart part) throws IOException {
        out.writeUTF(part.kind().name());
        out.writeUTF(part.face() == null ? "" : part.face().name());
        out.writeUTF(part.turn() == null ? "" : part.turn().name());
        out.writeDouble(part.coefficient());
        writeSpectrum(out, part.response());
        writeSpectrum(out, part.emission());
        out.writeDouble(part.heatCapacityJPerK());
        out.writeInt(part.samplePeriodTicks());
        out.writeBoolean(part.capability() != null);
        if (part.capability() != null) {
            out.writeUTF(part.capability().name());
            out.writeDouble(part.capability().requiredPowerW());
            out.writeDouble(part.capability().requiredDoseJ());
        }
        out.writeDouble(part.beamRadiusM());
    }

    private static OpticalPart readPart(DataInputStream in) throws IOException {
        OpticalPart.Kind kind = OpticalPart.Kind.valueOf(in.readUTF());
        String face = in.readUTF();
        String turn = in.readUTF();
        double coefficient = in.readDouble();
        Spectrum response = readSpectrum(in);
        Spectrum emission = readSpectrum(in);
        double heatCapacity = in.readDouble();
        int period = in.readInt();
        OpticalCapability capability = in.readBoolean()
                ? new OpticalCapability(in.readUTF(), in.readDouble(), in.readDouble()) : null;
        double beamRadius = in.readDouble();
        return new OpticalPart(kind, face.isEmpty() ? null : Facing.valueOf(face),
                turn.isEmpty() ? null : Facing.valueOf(turn), coefficient, response, emission,
                heatCapacity, period, capability, beamRadius);
    }
}
