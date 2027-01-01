package principia;

import industry.core.Pos;
import industry.optics.OpticalPart;
import industry.optics.OpticalWorld;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.network.PacketDistributor;

/** 光学网络面板的服务端权威：只按锚点所在网络解析，不接收客户端坐标。 */
final class OpticalMenu extends AbstractContainerMenu {
    static final int SETTING = 1000, TURN = 2000, BREAK_STAGE = 3000, BREAK_APPLY = 4000,
            BREAK_DISCARD = 4001, BOUNDARY_STAGE = 5000, ACTION_LIMIT = 512;
    private final BlockPos seed;
    private final Inventory inv;
    private final ServerLevel server;
    private long lastSent = -1;
    private long lastSignature = Long.MIN_VALUE;
    private final Set<Integer> pendingBreaks = new HashSet<>();
    private final Set<Integer> pendingBoundaries = new HashSet<>();

    static void open(ServerLevel level, BlockPos p, Player player) {
        if (!player.isCreative()) {
            MillTool.say(player, "试玩面板仅限创造模式。");
            return;
        }
        OpticalData.of(level).sync(level, p, level.getBlockState(p));
        player.openMenu(new SimpleMenuProvider((id, inventory, owner) ->
                new OpticalMenu(id, inventory, level, p.immutable()), Component.literal("光路网络")));
    }

    OpticalMenu(int id, Inventory inv) {
        this(id, inv, null, null);
    }

    private OpticalMenu(int id, Inventory inventory, ServerLevel level, BlockPos seed) {
        super(Principia.OPTICAL_MENU.get(), id);
        this.inv = inventory;
        this.server = level;
        this.seed = seed;
    }

    @Override
    public boolean stillValid(Player player) {
        if (server == null) return true;
        return player == inv.player && player.isCreative() && player.level() == server
                && server.hasChunkAt(seed)
                && server.getBlockState(seed).getBlock() instanceof OpticalBlock
                && player.distanceToSqr(seed.getX() + .5, seed.getY() + .5, seed.getZ() + .5) <= 64;
    }

    private void sendPanel() {
        if (server == null) return;
        OpticalWorld world = OpticalData.of(server).lookup(seed);
        if (world == null) return;
        world.commit();
        Optional<OpticalWorld.Segment> segment = world.segmentAt(OpticalData.pos(seed));
        if (segment.isEmpty()) return;
        long signature = signature(segment.get());
        if (signature != lastSignature) {
            pendingBreaks.clear();
            pendingBoundaries.clear();
            lastSignature = signature;
        }
        OpticalPanel panel = OpticalPanel.of(containerId, world, segment.get(), pendingBreaks, pendingBoundaries);
        if (inv.player instanceof ServerPlayer player) PacketDistributor.sendToPlayer(player, panel);
        lastSent = server.getGameTime();
    }

    private static long signature(OpticalWorld.Segment segment) {
        long hash = 1469598103934665603L;
        hash = (hash ^ segment.anchor().hashCode()) * 1099511628211L;
        for (OpticalWorld.Member member : segment.members()) {
            hash = (hash ^ member.pos().hashCode()) * 1099511628211L;
            hash = (hash ^ member.part().kind().ordinal()) * 1099511628211L;
        }
        for (OpticalWorld.Link link : segment.links()) {
            hash = (hash ^ link.from().hashCode()) * 1099511628211L;
            hash = (hash ^ link.direction().ordinal()) * 1099511628211L;
            hash = (hash ^ link.hit().hashCode()) * 1099511628211L;
            hash = (hash ^ link.outcome().ordinal()) * 1099511628211L;
        }
        for (OpticalWorld.Boundary boundary : segment.boundaries()) {
            hash = (hash ^ boundary.from().hashCode()) * 1099511628211L;
            hash = (hash ^ boundary.direction().ordinal()) * 1099511628211L;
            hash = (hash ^ boundary.target().hashCode()) * 1099511628211L;
            hash = (hash ^ (boundary.outgoing() ? 1 : 2)) * 1099511628211L;
        }
        return hash;
    }

    @Override
    public void broadcastChanges() {
        if (server != null && stillValid(inv.player) && server.getGameTime() - lastSent >= 4) sendPanel();
        super.broadcastChanges();
    }

    @Override
    public boolean clickMenuButton(Player player, int id) {
        if (server == null || player.containerMenu != this || !stillValid(player)) return false;
        OpticalWorld world = OpticalData.of(server).lookup(seed);
        if (world == null) return false;
        world.commit();
        Optional<OpticalWorld.Segment> segment = world.segmentAt(OpticalData.pos(seed));
        if (segment.isEmpty()) return false;
        List<OpticalWorld.Link> links = segment.get().links();
        List<OpticalWorld.Boundary> boundaries = segment.get().boundaries();
        if (id >= BREAK_STAGE && id < BREAK_STAGE + ACTION_LIMIT) {
            int linkIndex = id - BREAK_STAGE;
            if (linkIndex < 0 || linkIndex >= links.size()) return false;
            if (links.get(linkIndex).outcome() != OpticalWorld.Outcome.TRANSMITTED) return false;
            if (!pendingBreaks.add(linkIndex)) pendingBreaks.remove(linkIndex);
            sendPanel();
            return true;
        }
        if (id >= BOUNDARY_STAGE && id < BOUNDARY_STAGE + ACTION_LIMIT) {
            int boundaryIndex = id - BOUNDARY_STAGE;
            if (boundaryIndex < 0 || boundaryIndex >= boundaries.size()) return false;
            if (!pendingBoundaries.add(boundaryIndex)) pendingBoundaries.remove(boundaryIndex);
            sendPanel();
            return true;
        }
        if (id == BREAK_DISCARD) {
            pendingBreaks.clear();
            pendingBoundaries.clear();
            sendPanel();
            return true;
        }
        if (id == BREAK_APPLY) {
            if (pendingBreaks.isEmpty() && pendingBoundaries.isEmpty()) return false;
            for (int linkIndex : pendingBreaks) {
                if (linkIndex < 0 || linkIndex >= links.size()) return false;
                if (links.get(linkIndex).outcome() != OpticalWorld.Outcome.TRANSMITTED) return false;
            }
            for (int boundaryIndex : pendingBoundaries) {
                if (boundaryIndex < 0 || boundaryIndex >= boundaries.size()) return false;
            }
            for (int linkIndex : pendingBreaks) {
                OpticalWorld.Link link = links.get(linkIndex);
                boolean enabled = !world.isBreakpoint(link.from(), link.direction());
                if (!world.setBreakpoint(link.from(), link.direction(), enabled)) return false;
            }
            for (int boundaryIndex : pendingBoundaries) {
                OpticalWorld.Boundary boundary = boundaries.get(boundaryIndex);
                if (!world.setBreakpoint(boundary.from(), boundary.direction(), false)) return false;
            }
            pendingBreaks.clear();
            pendingBoundaries.clear();
            OpticalData.of(server).setDirty();
            lastSent = -1;
            sendPanel();
            return true;
        }
        boolean turn;
        int index;
        if (id >= TURN && id < TURN + ACTION_LIMIT) {
            turn = true;
            index = id - TURN;
        } else if (id >= SETTING && id < SETTING + ACTION_LIMIT) {
            turn = false;
            index = id - SETTING;
        } else return false;
        List<OpticalWorld.Member> members = segment.get().members();
        if (index < 0 || index >= members.size()) return false;
        Pos pos = members.get(index).pos();
        BlockPos at = OpticalData.block(pos);
        BlockState state = server.getBlockState(at);
        if (!(state.getBlock() instanceof OpticalBlock block)) return false;
        BlockState next;
        if (turn) {
            if (!block.type.usesTurn()) return false;
            next = state.setValue(OpticalBlock.TURN,
                    OpticalBlock.nextTurn(state.getValue(OpticalBlock.FACING), state.getValue(OpticalBlock.TURN)));
        } else {
            next = state.setValue(OpticalBlock.SETTING, (state.getValue(OpticalBlock.SETTING) + 1) % 3);
        }
        if (!server.setBlockAndUpdate(at, next)) return false;
        OpticalData data = OpticalData.of(server);
        data.sync(server, at, next);
        data.setDirty();
        lastSent = -1;
        sendPanel();
        return true;
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        return ItemStack.EMPTY;
    }
}
