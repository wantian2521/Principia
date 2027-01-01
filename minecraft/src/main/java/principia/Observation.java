package principia;

import industry.core.*;
import industry.optics.Facing;
import industry.optics.OpticalPart;
import industry.optics.OpticalWorld;
import industry.optics.Spectrum;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import static principia.FactoryData.*;
import static principia.Goggles.Module.*;

/** One bounded, read-only snapshot for one observer. No client-supplied positions. */
record Observation(ResourceLocation dimension, BlockPos target, int mask, List<Row> rows,
                   Direction rotation, Path path) implements CustomPacketPayload {
    record Row(int color,String text,String brief,int priority) {
        Row(int color,String text) { this(color,text,text,color==ALERT?5:1); }
    }
    record Path(BlockPos anchor,Direction normal,Direction feed,BlockPos inlet,BlockPos outlet,boolean blocked,BlockPos support) {}
    private static final int ALERT=0xffff9077;
    private static final Type<Observation> TYPE=new Type<>(ResourceLocation.fromNamespaceAndPath(Principia.ID,"observation"));
    static final StreamCodec<FriendlyByteBuf,Observation> CODEC=StreamCodec.of((b,o)->{
        b.writeResourceLocation(o.dimension); b.writeBlockPos(o.target); b.writeByte(o.mask);
        b.writeCollection(o.rows,(buf,r)->{ buf.writeInt(r.color); buf.writeUtf(r.text,128); buf.writeBoolean(!r.brief.equals(r.text));
            if (!r.brief.equals(r.text)) buf.writeUtf(r.brief,96); buf.writeByte(r.priority); });
        b.writeNullable(o.rotation,FriendlyByteBuf::writeEnum);
        b.writeNullable(o.path,(buf,p)->{
            buf.writeBlockPos(p.anchor); buf.writeEnum(p.normal);
            buf.writeNullable(p.feed,FriendlyByteBuf::writeEnum); buf.writeBlockPos(p.inlet); buf.writeBlockPos(p.outlet); buf.writeBoolean(p.blocked);
            buf.writeNullable(p.support,(out,pos)->out.writeBlockPos(pos));
        });
    },b->new Observation(b.readResourceLocation(),b.readBlockPos(),b.readUnsignedByte(),
        b.readCollection(FriendlyByteBuf.limitValue(ArrayList::new,24),buf->{
            int color=buf.readInt(); String text=buf.readUtf(128);
            return new Row(color,text,buf.readBoolean()?buf.readUtf(96):text,buf.readUnsignedByte());
        }),
        b.readNullable(buf->buf.readEnum(Direction.class)),
        b.readNullable(buf->new Path(buf.readBlockPos(),buf.readEnum(Direction.class),
            buf.readNullable(in->in.readEnum(Direction.class)),buf.readBlockPos(),buf.readBlockPos(),buf.readBoolean(),buf.readNullable(in->in.readBlockPos())))));
    @Override public Type<Observation> type() { return TYPE; }

    // Client main thread only. Never retain a disconnected player or load client classes on the server.
    private static WeakReference<Player> viewer=new WeakReference<>(null);
    private static Observation latest;
    private static int received;
    private static net.minecraft.world.item.component.ItemContainerContents knownContents;
    private static int knownMask;
    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("2").playToClient(TYPE,CODEC,(o,ctx)->{
            viewer=new WeakReference<>(ctx.player()); received=ctx.player().tickCount; latest=o;
        });
    }
    static Observation current(Player p,BlockPos at) {
        if (latest==null || viewer.get()!=p || p.tickCount-received>8 || !latest.target.equals(at)
                || !p.level().dimension().location().equals(latest.dimension)) return null;
        var helmet=p.getItemBySlot(EquipmentSlot.HEAD);
        if (!helmet.is(Principia.GOGGLES.get())) return null;
        // Components are immutable. Re-read the four stacks only on an actual change.
        var contents=Goggles.contents(helmet);
        if (contents!=knownContents) { knownContents=contents; knownMask=Goggles.mask(helmet); }
        return knownMask==latest.mask ? latest : null;
    }
    static void tick(PlayerTickEvent.Post event) {
        if (!(event.getEntity() instanceof ServerPlayer p) || (p.tickCount+p.getId())%4!=0
                || !p.isAlive() || p.isSpectator()) return;
        int mask=Goggles.mask(p.getItemBySlot(EquipmentSlot.HEAD));
        if (mask==0 || !(p.pick(Math.min(6,p.blockInteractionRange()),1,false) instanceof BlockHitResult hit)
                || hit.getType()!=HitResult.Type.BLOCK) return;
        var snapshot=sample(p.serverLevel(),hit,mask);
        if (snapshot!=null) PacketDistributor.sendToPlayer(p,snapshot);
    }
    private static Direction direction(Axis axis,int sign) {
        return sign==0 ? null : Direction.fromAxisAndDirection(Direction.Axis.valueOf(axis.name()),
                sign>0 ? Direction.AxisDirection.POSITIVE : Direction.AxisDirection.NEGATIVE);
    }
    private static String fmt(String pattern,Object... args) { return String.format(Locale.ROOT,pattern,args); }
    static Observation sample(ServerLevel level,BlockHitResult hit,int mask) {
        BlockPos at=hit.getBlockPos();
        if (mask==0 || !level.hasChunkAt(at)) return null;
        BlockState targetState=level.getBlockState(at);
        if (targetState.getBlock() instanceof OpticalBlock) return opticalSample(level,at,mask);
        if (!(targetState.getBlock() instanceof MachineBlock b)) return null;
        FactoryData data=of(level);
        Workshop w=data.lookup(at);
        Pos p=pos(at);
        Part part=w==null ? null : w.partsView().get(p);
        if (part==null) return null;
        var rows=new ArrayList<Row>();
        Direction rotation=null;
        boolean frame=b.type==ComponentType.FRAME;
        if (IDENTITY.in(mask)) {
            String spec=switch (b.type) {
                case MOTOR -> fmt("创造动力源 · %.0f kN·m",part.maxTorque()/1000);
                case ROLL -> fmt("光面轧辊 · Ø%.0f mm",part.radius()*2000);
                case GEAR_20,GEAR_40,GEAR_60 -> part.teeth()+" 齿齿轮";
                case FLYWHEEL -> fmt("飞轮 · %.0f kg·m²",part.inertia());
                case SHAFT -> "传动轴";
                case BEARING -> "轴承";
                case BELT -> "机械输送带";
                case FRAME -> "支撑机架";
            };
            rows.add(new Row(IDENTITY.color,frame ? spec : spec+"  /  "+part.axis()+" 轴",spec,1));
        }
        if (frame) {
            if (PATH.in(mask) || rows.isEmpty()) rows.add(new Row(PATH.in(mask)?PATH.color:0xffa8bfcb,"静态支撑 · 无转轴"));
        } else {
            if (MOTION.in(mask)) {
                double omega=w.speed(p);
                rotation=direction(part.axis(),(int)Math.signum(omega));
                rows.add(new Row(MOTION.color,fmt("%+.1f RPM  /  %+.2f rad/s",omega*30/Math.PI,omega),fmt("%+.1f RPM",omega*30/Math.PI),3));
                if (part.radius()>0) rows.add(new Row(MOTION.color,fmt(b.type==ComponentType.BELT?"带速  %.3f m/s":"辊面线速  %.3f m/s",Math.abs(omega)*part.radius()),fmt("%.2f m/s",Math.abs(omega)*part.radius()),b.type==ComponentType.BELT?4:0));
            }
            if (DRIVE.in(mask)) w.observe(p).ifPresent(train->{
                var shaft=train.shaft();
                rows.add(new Row(DRIVE.color,"整链折算 · 负载 / 启动能力","",0));
                rows.add(new Row(DRIVE.color,fmt("%.2f / %.2f kN·m",shaft.requiredTorque()/1000,Math.abs(shaft.signedStartingTorque())/1000),fmt("负载 %.1f kN·m",shaft.requiredTorque()/1000),2));
                rows.add(new Row(DRIVE.color,fmt("加工需求估算  %.2f kW",train.loadWatts()/1000),fmt("%.2f kW",train.loadWatts()/1000),1));
                rows.add(new Row(DRIVE.color,fmt("阻尼 %.1f W  /  储能 %.2f kJ",train.lossWatts(),train.energyJ()/1000),"",0));
            });
        }
        if (DRIVE.in(mask)) w.rating(p).ifPresent(r->{
            boolean fast=r.speedFraction()>=.8;
            rows.add(new Row(fast?ALERT:DRIVE.color,fmt("%s %.0f RPM · %.0f%%",r.governed()?"限速中":fast?"临近极限":"链限速",
                    r.maxOmega()*30/Math.PI,100*r.speedFraction()),fmt("%s %.0f%%",r.governed()?"限速中":"转速",100*r.speedFraction()),fast?7:0));
            if (fast) rows.add(new Row(ALERT,"限速件  "+block(r.limitingPart()).toShortString(),"",0));
            if (r.loadFraction()>=.8) rows.add(new Row(ALERT,fmt("%s · 启动需求 %.0f%%",r.loadFraction()>=1?"过载":"高负载",100*r.loadFraction())));
        });
        Path path=null;
        if (PATH.in(mask) && !frame) {
            if (w.locked(p)) rows.add(new Row(ALERT,"传动锁死 · 检查齿轮闭环"));
            if (part.isRoll()) path=inspect(level,data,w,hit,rows);
            else if (b.type==ComponentType.BELT) path=belt(level,w,p,rows);
            else if (!w.locked(p)) rows.add(w.powered(p) ? new Row(PATH.color,"传动链 · 已接动力") : new Row(ALERT,"传动链 · 未接动力"));
        }
        return new Observation(level.dimension().location(),at,mask,List.copyOf(rows),rotation,path);
    }
    private static String bandSummary(Spectrum spectrum) {
        String[] names={"UV","可见","近红外","中红外"};
        StringBuilder builder=new StringBuilder();
        int count=0;
        for (int i=0;i<Spectrum.BANDS;i++) if (spectrum.band(i)>1e-9) {
            if (count++>0) builder.append('/');
            builder.append(names[i]);
        }
        if (count==0) return "无";
        return count==Spectrum.BANDS ? "全通" : builder.toString();
    }

    private static String facingShort(Facing facing) {
        if (facing==null) return "—";
        return switch (facing) {
            case POS_X -> "东";
            case NEG_X -> "西";
            case POS_Y -> "上";
            case NEG_Y -> "下";
            case POS_Z -> "南";
            case NEG_Z -> "北";
        };
    }

    /** 护目镜光学显示模块：只读当前方块在所在光路分段中的输入、输出与自身性质。 */
    private static Observation opticalSample(ServerLevel level,BlockPos at,int mask) {
        if (!OPTICAL.in(mask)) return null;
        OpticalData data=OpticalData.of(level);
        data.sync(level,at,level.getBlockState(at));
        OpticalWorld world=data.lookup(at);
        if (world==null) return null;
        world.commit();
        Pos p=pos(at);
        OpticalPart part=world.part(p).orElse(null);
        var reading=world.read(p);
        if (part==null || reading.isEmpty()) return null;
        var r=reading.get();
        var rows=new ArrayList<Row>();
        OpticalWorld.Segment segment=world.segmentAt(p).orElse(null);
        boolean onBoundary=false;
        if (segment!=null) {
            for (var link : segment.links()) if (link.from().equals(p)
                    && world.isBreakpoint(link.from(),link.direction())) onBoundary=true;
            for (var boundary : segment.boundaries()) if (boundary.from().equals(p)
                    || boundary.target().equals(p)) onBoundary=true;
        }
        String kind=OpticalData.kindName(part.kind());
        String state=OpticalData.stateName(r.state());
        rows.add(new Row(OPTICAL.color,kind+" · "+state+(onBoundary?" · 断点":""),
                kind+" "+state+(onBoundary?" 断点":""),5));
        rows.add(new Row(OPTICAL.color,fmt("入 %.2f W · 出 %.2f W · 吸 %.2f W · 光斑 %.3f m",
                r.incident().total(),r.outgoing().total(),r.absorbed().total(),r.spotRadiusM()),
                fmt("入%.2f 出%.2f 吸%.2f",r.incident().total(),r.outgoing().total(),r.absorbed().total()),4));
        String property;
        switch (part.kind()) {
            case SOURCE -> property=fmt("档位 %.0f%% · 发射 %s",world.sourceLevel(p)*100,bandSummary(part.emission()));
            case MIRROR -> property=fmt("反射 %.0f%% · %s→%s",part.coefficient()*100,
                    facingShort(part.face()),facingShort(part.turn()));
            case SPLITTER -> property=fmt("反射 %.0f%% / 透射 %.0f%% · 转向 %s",part.coefficient()*100,
                    (1-part.coefficient())*100,facingShort(part.turn()));
            case FILTER -> property="通带 "+bandSummary(part.response());
            case LENS -> property=fmt("焦距 %.2f m · 透射 %s",part.coefficient(),bandSummary(part.response()));
            case SENSOR -> property=fmt("耦合 %s · 每 %d 刻采样",bandSummary(part.response()),part.samplePeriodTicks());
            case ABSORBER -> property=fmt("热容 %.0f J/K",part.heatCapacityJPerK());
            case PROCESSOR -> property=fmt("能力 %s · 门槛 %.0f W / %.0f J",part.capability().name(),
                    part.capability().requiredPowerW(),part.capability().requiredDoseJ());
            default -> property="";
        }
        rows.add(new Row(OPTICAL.color,property,property,3));
        switch (part.kind()) {
            case ABSORBER -> rows.add(new Row(OPTICAL.color,fmt("储热 %.1f J · %.2f °C",
                    r.storedJ(),world.temperatureC(p)),"",2));
            case PROCESSOR -> rows.add(new Row(OPTICAL.color,fmt("剂量 %.1f / %.1f J · %s",
                    r.storedJ(),part.capability().requiredDoseJ(),r.ready()?"能力就绪":"剂量累积中"),"",2));
            case SENSOR -> rows.add(new Row(OPTICAL.color,r.sample()
                    .map(sample -> fmt("信号 %.2f W @ 第 %d 刻",sample.measured().total(),sample.tick()))
                    .orElse("等待下一次采样"),"",2));
            default -> { }
        }
        if (segment!=null) {
            String flow=fmt("界入 %.2f W · 界出 %.2f W",segment.balance().inflow().total(),
                    segment.balance().outflow().total());
            rows.add(new Row(OPTICAL.color,fmt("分段 %d 件 · %s",segment.members().size(),flow),
                    onBoundary?flow:"",onBoundary?4:1));
            for (var link : segment.links()) {
                if (!link.from().equals(p) || !world.isBreakpoint(link.from(),link.direction())) continue;
                String target=link.hit().map(hit -> block(hit).toShortString()).orElse("逸出");
                rows.add(new Row(OPTICAL.color,fmt("断点(段内) %s → %s · %.2f W",
                        facingShort(link.direction()),target,link.flux().total()),"",2));
            }
            for (var boundary : segment.boundaries()) {
                if (boundary.outgoing() && boundary.from().equals(p)) {
                    rows.add(new Row(OPTICAL.color,fmt("断点出 %s → %s · %.2f W",
                            facingShort(boundary.direction()),block(boundary.target()).toShortString(),
                            boundary.flux().total()),"",2));
                } else if (!boundary.outgoing() && boundary.target().equals(p)) {
                    rows.add(new Row(OPTICAL.color,fmt("断点入 %s · %s → %s · %.2f W",
                            facingShort(boundary.direction()),block(boundary.from()).toShortString(),
                            block(boundary.target()).toShortString(),boundary.flux().total()),"",2));
                }
            }
        }
        return new Observation(level.dimension().location(),at,mask,List.copyOf(rows),null,null);
    }

    private static Path belt(ServerLevel level,Workshop w,Pos p,List<Row> rows) {
        Lane lane=Conveyor.lane(w,p);
        var reading=w.read(lane).orElseThrow();
        int sign=w.batchDirection(lane);
        if (sign==0) sign=Conveyor.sign(w,lane);
        if (sign==0) { rows.add(new Row(ALERT,"带轮未接动力")); return null; }
        BlockPos inlet=block(w.port(lane,-sign).pos()), exit=block(w.port(lane,sign).pos());
        boolean blocked=reading.state()==Workshop.State.OUTPUT_BLOCKED ||
                (w.receiver(lane,sign)==null && !MillOutput.clear(level,exit));
        String status=!w.powered(p)?"带轮未接动力":reading.state()==Workshop.State.WRONG_DIRECTION?"逆向 · 请取回":
                blocked?"出口受阻":reading.piece().isEmpty()?"空带":fmt("输送 %.0f%%",reading.progress()*100);
        boolean fault=blocked || !w.powered(p) || reading.state()==Workshop.State.WRONG_DIRECTION;
        rows.add(new Row(fault?ALERT:PATH.color,status,status,fault?7:4));
        rows.add(new Row(PATH.color,"入口 "+inlet.toShortString(),"",0));
        rows.add(new Row(blocked?ALERT:PATH.color,"出口 "+exit.toShortString(),"",0));
        if (blocked) rows.add(new Row(ALERT,"查下游动力、方向、自动送料与辊隙","",0));
        return new Path(block(p),Direction.UP,direction(lane.axis(),sign),inlet,exit,blocked,null);
    }
    private static Path inspect(ServerLevel level,FactoryData data,Workshop w,BlockHitResult hit,List<Row> rows) {
        Nip nip=MillTool.find(w,hit.getBlockPos(),hit.getLocation());
        if (nip==null) { rows.add(new Row(ALERT,"未配对 · 检查平行辊与区块")); return null; }
        Lane lane=Lane.of(nip);
        var d=w.diagnose(lane).orElseThrow();
        var c=data.lookup(nip);
        if (c==null) c=new MillControl();
        var reading=d.reading();
        boolean pending=c.pending(w,nip)!=null, occupied=reading.piece().isPresent();
        int sign=occupied || pending ? c.batchSign(nip) : c.sign(w,nip);
        var status=MillMenu.status(w,nip,c,reading,pending,d.missingSupports());
        rows.add(new Row(PATH.color,fmt("%s  /  辊隙 %.1f mm",MillTool.title(w,nip),d.gapM()*1000),fmt("%s %.1f mm",MillTool.title(w,nip).replace("轧机 · ","").replace("轧机控制台","辊隙"),d.gapM()*1000),4));
        boolean fault=switch(status) { case IDLE,RUNNING,STOPPED,FINISH -> false; default -> true; };
        String progress=pending ? " · 成品待取" : occupied ? fmt(" · %.0f%%",Math.floor(reading.progress()*100)) : "";
        rows.add(new Row(fault?ALERT:PATH.color,status.label+progress,status.label+progress,fault?7:4));
        BlockPos support=null;
        if (!d.missingSupports().isEmpty()) {
            support=block(d.missingSupports().getFirst());
            rows.add(new Row(ALERT,"查轴承与机架  "+support.toShortString(),"查轴承与机架",5));
        }
        boolean blocked=pending || reading.state()==Workshop.State.OUTPUT_BLOCKED;
        Direction feed=direction(nip.feedAxis(),sign);
        BlockPos inlet=block(nip.anchor()), exit=inlet;
        if (feed!=null) {
            inlet=block(w.port(lane,-sign).pos());
            rows.add(new Row(PATH.color,(c.auto?"自动":"手动")+"入口 "+(sign>0?"-":"+")+nip.feedAxis()+"  "+inlet.toShortString(),"",0));
            Lane next=w.port(lane,sign);
            exit=block(next.pos());
            boolean downstream=w.receiver(lane,sign)!=null;
            boolean loaded=level.isInWorldBounds(exit) && level.hasChunkAt(exit);
            blocked |= !downstream && (!loaded || !level.isEmptyBlock(exit));
            String label=!loaded?"出口不可用":blocked?"出口受阻":downstream?"下游":"出口";
            rows.add(new Row(blocked?ALERT:PATH.color,label+" "+(sign>0?"+":"-")+nip.feedAxis()+"  "+exit.toShortString(),label+" "+(sign>0?"+":"-")+nip.feedAxis(),blocked?5:0));
        }
        return new Path(block(nip.anchor()),direction(nip.normal(),1),feed,inlet,exit,blocked,support);
    }
}
