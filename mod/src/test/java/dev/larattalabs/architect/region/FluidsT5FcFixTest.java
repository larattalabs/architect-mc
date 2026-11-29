package dev.larattalabs.architect.region;

import static dev.larattalabs.architect.region.FluidsT5FFixTest.call;
import static dev.larattalabs.architect.region.FluidsT5FFixTest.method;
import static dev.larattalabs.architect.region.FluidsT5FFixTest.setStatic;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.larattalabs.architect.site.DurableFile;
import dev.larattalabs.architect.survival.StockLedger;
import dev.larattalabs.architect.txn.Await;
import dev.larattalabs.architect.txn.Effect;
import dev.larattalabs.architect.txn.TxnCore;
import dev.larattalabs.architect.txn.TxnEntry;
import dev.larattalabs.architect.txn.TxnEnv;
import dev.larattalabs.architect.txn.TxnStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * (T5Fc fix round) The GPT review of 081d5c53..25748ae8 (NOT SAFE: 6 P1, 8 P2), one test per finding, red first, through the real adapters
 * on {@link MemFluidWorld} and, where a txn's order matters, a real {@link TxnCore} installed as the server's core (in-memory txn.json,
 * a barrier the test can refuse, a crash at a named point and a reload of the core from its store).
 */
class FluidsT5FcFixTest {
	// a lava pit of three cells, two in chunk 0,0 (x 14, 15) and one in chunk 1,0 (x 16); a water pool at x 15 whose east neighbour is in 1,0
	static final String IR = "{\"parts\":[{\"id\":\"pit\",\"stage\":\"fluids\",\"ops\":[{\"op\":\"fluid\",\"id\":\"pit\",\"part\":\"q\",\"fluid\":\"lava\","
		+ "\"level\":60,\"cells\":[[14,5,60,60],[15,5,60,60],[16,5,60,60]],\"shell\":[[13,5,59,60]],\"spill\":[[17,5,60,60]],\"settleTicks\":80}]},"
		+ "{\"id\":\"pool\",\"stage\":\"fluids\",\"ops\":[{\"op\":\"fluid\",\"id\":\"pool\",\"part\":\"p\",\"fluid\":\"water\",\"level\":60,"
		+ "\"cells\":[[15,9,60,60]],\"shell\":[[14,9,59,60]],\"settleTicks\":35}]}]}";
	// two lava bodies, pb written after pa (a course: drained in reverse, pb first); pa's cell in chunk 0,0, pb's in 1,0
	static final String IR2 = "{\"parts\":[{\"id\":\"pa\",\"stage\":\"fluids\",\"ops\":[{\"op\":\"fluid\",\"id\":\"pa\",\"part\":\"a\",\"fluid\":\"lava\","
		+ "\"level\":60,\"cells\":[[15,5,60,60]],\"shell\":[[14,5,59,60]],\"settleTicks\":80}]},{\"id\":\"pb\",\"stage\":\"fluids\",\"ops\":[{\"op\":\"fluid\","
		+ "\"id\":\"pb\",\"part\":\"b\",\"fluid\":\"lava\",\"level\":60,\"cells\":[[16,5,60,60]],\"shell\":[[17,5,59,60]],\"after\":[\"pa\"],\"settleTicks\":80}]}]}";
	static final long A = BlockPos.asLong(14, 60, 5), B = BlockPos.asLong(15, 60, 5), C = BlockPos.asLong(16, 60, 5);
	static final long POOL = BlockPos.asLong(15, 60, 9), POOL_EAST = BlockPos.asLong(16, 60, 9);

	@TempDir
	Path world;
	RegionsImpl.Live l;
	RegionFluids.Regional st;
	MemFluidWorld w;
	String rec;
	BlockState LAVA, AIR, WATER;
	Env env;
	TxnCore core;
	TxnCore.BeginGuard wasGuard;
	dev.larattalabs.architect.site.Groups.FluidsExtras wasExtras;
	/** (round 2) The ledger as its last confirmed save left it (the scoop's L saves it at once; a restart reloads it from here). */
	JsonObject ledgerDisk;
	StockLedger ledger;

	@BeforeAll
	static void boot() {
		Boot.boot();
	}

	@BeforeEach
	void setUp() throws Exception {
		LAVA = Blocks.LAVA.defaultBlockState();
		AIR = Blocks.AIR.defaultBlockState();
		WATER = Blocks.WATER.defaultBlockState();
		w = new MemFluidWorld();
		FluidTxns.testWorld = e -> w;
		env = new Env();
		env.onBarrier = () -> w.saveAll(); // (the core's barrier: every chunk flushed)
		wasGuard = TxnCore.BEGIN_GUARD;
		TxnCore.BEGIN_GUARD = null;
		newCore(null);
		ledger = new StockLedger();
		ledger.credit("seed", Map.of(StockLedger.BUCKET, 10), 1000, s -> 64); // ten empty buckets in the pile
		FluidTxns.testLedger = o -> ledger;
		ledgerDisk = ledger.toJson();
		env.onKill = () -> ledgerDisk = ledger.toJson(); // (every kill point follows a durable step; only the L changes the ledger, saving it)
		wasExtras = dev.larattalabs.architect.site.Groups.FLUIDS_EXTRAS;
	}

	@AfterEach
	void tearDown() throws Exception {
		FluidTxns.testWorld = null;
		FluidTxns.testLedger = null;
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", null);
		FluidTxns.testCore = null;
		FluidTxns.testHeld = null;
		RegionFluids.testFlowing = null;
		RegionFluids.extraStrays = null;
		RegionStore.failNext = null;
		RegionStore.failSticky = false;
		dev.larattalabs.architect.site.Groups.FLUIDS_EXTRAS = wasExtras;
		TxnCore.BEGIN_GUARD = wasGuard;
		RegionsImpl.dropLive("t5fx");
		RegionFluids.forget(null);
	}

	/** A fresh core over the env's txn.json ({@code doc}: as on disk; null: empty), installed as the server's, recovered. */
	void newCore(JsonObject doc) throws Exception {
		core = new TxnCore(env);
		for (var k : List.of(FluidTxns.CHARGE_KIND, FluidTxns.DRAIN_KIND, FluidTxns.WRITE_KIND, FluidTxns.ADOPT_KIND, FluidTxns.SCOOP_KIND, FluidTxns.STRAY_KIND)) {
			core.register(k); // (FluidTxns.register's kinds, without its dev-environment flags)
		}
		core.load(doc, null);
		FluidTxns.testCore = core;
		core.recover();
	}

	/** A restart: the record read again from fluids.json, the core from txn.json, recovery run. */
	void restart() throws Exception {
		RegionFluids.forget(null);
		st = RegionFluids.of(l);
		ledger = StockLedger.fromJson(ledgerDisk.deepCopy()); // (round 2) the ledger read back from its saved snapshot, never the live object
		newCore(env.disk == null ? null : env.disk.deepCopy());
	}

	void region(String ir, String survival) {
		RegionRec r = new RegionRec("t5fx", "p1", "sha", "steward", new JsonObject(), "minecraft:overworld", new int[] {0, 40, 0, 31, 90, 31}, 1L);
		if (survival != null) {
			r.survival = JsonParser.parseString(survival).getAsJsonObject();
		}
		l = new RegionsImpl.Live(r, Ir.lenient(JsonParser.parseString(ir).getAsJsonObject(), r.claim), world);
		RegionsImpl.putLive(l);
		st = RegionFluids.of(l);
		assertNotNull(st);
		st.prov = true;
		rec = FluidTxns.recKey(l);
	}

	/** The pit (and pool) written: the cells standing, WROTE, their befores air; the record saved; every chunk saved. */
	void pit(String survival) {
		region(IR, survival);
		for (long p : new long[] {A, B, C}) {
			w.put(p, LAVA);
			mark(p, "WROTE");
			st.states.get("pit").before.put(p, "minecraft:air");
		}
		st.states.get("pit").state = "settled";
		w.put(POOL, WATER);
		mark(POOL, "WROTE");
		st.states.get("pool").before.put(POOL, "minecraft:air");
		st.states.get("pool").state = "settled";
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
	}

	void mark(long p, String m) {
		var ms = w.marks(BlockPos.getX(p) >> 4, BlockPos.getZ(p) >> 4, rec);
		ms.put(w.index(p), FluidProv.Mark.valueOf(m));
		w.putMarks(BlockPos.getX(p) >> 4, BlockPos.getZ(p) >> 4, rec, ms);
	}

	String markName(long p) {
		var m = w.mark(p, rec);
		return m == null ? null : m.name();
	}

	FluidTxns.Step drain() {
		return FluidTxns.removalDrain(null, null, l, st, "g1", false);
	}

	TxnEntry open(String kind) {
		return core.open().stream().filter(t -> kind.equals(t.kind)).findFirst().orElse(null);
	}

	int[] sum() {
		return FluidTxns.scoopSum(st, w);
	}

	// ------------------------------------------------------------------ P1-1: l from owned removals, never a standing count

	@Test
	void p1_1_aPlayersSourceInAWroteCellIsNeitherDrainedNorRefunded() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		// the player harvested A and put lava back from their own bucket (a Placed record): theirs now
		w.put(A, LAVA);
		w.playerPlaced.add(A);
		assertEquals(FluidTxns.Step.Kind.DONE, drain().kind());
		assertEquals(LAVA, w.get(A), "the player's source stays");
		assertEquals(AIR, w.get(B));
		assertEquals(AIR, w.get(C));
		int[] s = sum();
		assertNotNull(s, "every drain receipt is on disk");
		assertEquals(2, s[0], "refunded only what the drain took (B, C); A is the player's (red: the standing count refunded 3)");
	}

	@Test
	void p1_1_aFlowingDrainTakesSourcesOnlyAndARefusedSourceHolds() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		BlockState flow = RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.LAVA, 6);
		w.put(BlockPos.asLong(17, 60, 5), flow);
		w.refuse.add(B);
		FluidTxns.Step g = FluidTxns.removalDrain(null, null, l, st, "g1", true);
		assertTrue(g.kind() != FluidTxns.Step.Kind.DONE, "a refused source holds the flowing drain W too (red: Placed.set's answer ignored)");
		assertEquals(flow, w.get(BlockPos.asLong(17, 60, 5)), "a flowing drain takes the sources only: the flow dies by itself (red: the unit's world never took that path)");
		assertEquals("DRAINED", markName(A), "the accepted source keeps its entitlement");
		w.refuse.clear();
		core.tick();
		core.open().forEach(core::drive);
		assertNotNull(sum());
		assertEquals(3, sum()[0]);
	}

	// ------------------------------------------------------------------ P1-2: a partly refused W keeps the accepted cells' entitlement

	@Test
	void p1_2_aPartlyRefusedDrainKeepsTheAcceptedRemovalAcrossACrash() throws Exception {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		w.refuse.add(B); // a hold refuses B; A (same chunk) drains
		FluidTxns.Step g = drain();
		assertTrue(g.kind() != FluidTxns.Step.Kind.DONE);
		assertEquals(AIR, w.get(A));
		assertEquals(LAVA, w.get(B));
		w.saveAll(); // an autosave holds the partly drained chunk; then a crash
		restart();
		w.refuse.clear();
		core.open().forEach(core::drive);
		assertNull(open(FluidTxns.DRAIN), "the drain retired");
		assertEquals(3, sum()[0], "A (drained before the refusal), B and C refunded (red: A read as harvested, refunded 0: lost)");
	}

	// ------------------------------------------------------------------ P1-3: the legacy allocation frozen before any mark changes

	@Test
	void p1_3_theLegacyBudgetIsFrozenInTheIntent() {
		region(IR2, "{\"on\":true,\"chargedAt\":5,\"charged\":{\"minecraft:lava_bucket\":1}}");
		long pa = BlockPos.asLong(15, 60, 5), pb = BlockPos.asLong(16, 60, 5);
		st.states.get("pa").before.put(pa, "minecraft:air"); // never delivered (lost at a K4): no mark, air
		st.states.get("pb").before.put(pb, "minecraft:air");
		mark(pb, "WROTE"); // delivered, then the player bucketed it
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
		assertEquals(FluidTxns.Step.Kind.DONE, drain().kind());
		int[] s = sum();
		assertEquals(0, s[0], "charged 1 = the player's 1: nothing to refund (red: pb's mark deleted first, pa got the budget: minted 1)");
	}

	// ------------------------------------------------------------------ P1-4: a system drain's removal keeps its entitlement

	@Test
	void p1_4_aHeldDrainOfADeliveredPaidSourceIsRefundedAtTheRemoval() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		RegionFluids.Body b = st.body("pit");
		FluidTxns.Step h = FluidTxns.hold(l, st, b, "uncontained", "TEST recheck", List.of());
		assertEquals(FluidTxns.Step.Kind.DONE, h.kind(), "the held body's drain txn retired: " + h.detail());
		assertEquals(AIR, w.get(A));
		assertEquals("DRAINED", markName(A), "Architect's own removal of a delivered paid source: its entitlement stays with its block");
		assertEquals(FluidTxns.Step.Kind.DONE, drain().kind());
		assertEquals(3, sum()[0], "the removal refunds the three sources the recheck drained (red: read as taken, refunded 0)");
	}

	// ------------------------------------------------------------------ P1-5: one chunk-key convention

	@Test
	void p1_5_strayPlansEachChunkInItsOwnCoordinates() {
		pit(null);
		st.removal = "restoring";
		List<Long> chunks = List.of(ChunkPos.pack(100, 7), ChunkPos.pack(-3, 5));
		env.okLeft = 1; // (round 2: the stray W runs on the unit's world now) the effects barrier refuses: the intent stays open to read
		FluidTxns.stray(l, st, "g1", chunks);
		TxnEntry t = open(FluidTxns.STRAY);
		assertNotNull(t, "the stray txn (its W needs a level: held in a unit)");
		List<String> at = new ArrayList<>();
		for (Effect e : t.effects()) {
			if ("fluid.stray".equals(e.op())) {
				JsonArray c = e.data().getAsJsonArray("chunks").get(0).getAsJsonArray();
				at.add(c.get(0).getAsInt() + "," + c.get(1).getAsInt());
			}
		}
		assertEquals(List.of("100,7", "-3,5"), at, "(red: x and z transposed, the real chunk marked done)");
	}

	// ------------------------------------------------------------------ P1-6: the restart fallback only for legacy records

	@Test
	void p1_6_aRestartInTheStrayPassRedrainsOnlyALegacyRecord() {
		pit(null);
		st.removal = "restoring";
		st.redrained = false;
		st.drainReceipts = new JsonArray();
		var m = method(RegionFluids.class, "restartRedrains", RegionFluids.Regional.class);
		assertFalse((Boolean) call(m, st), "a T5Fc record recovers by its receipts: never the raw drain of every source");
		st.drainReceipts = null;
		assertTrue((Boolean) call(m, st), "a record drained before T5Fc (no index) keeps 8c's fallback");
	}

	// ------------------------------------------------------------------ P2-7: the escape's W is the intent's, chunk-local

	@Test
	void p2_7_anEscapePlansItsClosureAndEachWLeavesTheRecordAlone() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		List<String> state = new ArrayList<>();
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) p -> {
			if (p.endsWith("fluid.drain:drain") && state.isEmpty()) {
				state.add(st.states.get("pit").state); // the record as the first W left it
			}
		});
		env.okLeft = 1; // the effects barrier refuses: the txn stays open to read its intent
		FluidTxns.escape(l, st, st.body("pit"), "escaped", "escaped", List.of(new long[] {18, 60, 5}));
		TxnEntry t = open(FluidTxns.DRAIN);
		assertNotNull(t);
		Effect w0 = t.effects().stream().filter(e -> "fluid.escape".equals(e.op())).findFirst().orElseThrow();
		assertTrue(w0.data().has("closure"), "the upstream closure is in the intent (red: recomputed at each W)");
		assertEquals(AIR, w.get(A));
		assertEquals(List.of("settled"), state, "a W writes the world only; the record is the R's (red: the first W set drained, steering the next)");
	}

	@Test
	void p2_7_abortFlowingWritesOnlyItsFilteredChunk() {
		var m = method(RegionFluids.class, "abortFlowing", FluidWorld.class, RegionFluids.Regional.class, RegionFluids.Body.class, RegionFluids.BodyState.class,
			java.util.function.LongPredicate.class);
		pit(null);
		Object n = call(m, w, st, st.body("pit"), st.states.get("pit"), (java.util.function.LongPredicate) p -> RegionFluids.inChunk(p, 1, 0));
		assertEquals(LAVA, w.get(A), "chunk 0,0 untouched by chunk 1,0's abort");
		assertEquals(AIR, w.get(C));
		assertEquals(1, ((Number) n).intValue());
	}

	// ------------------------------------------------------------------ P2-8: ticks from geometry

	@Test
	void p2_8_aBorderNeighbourIsTickedByItsOwnChunksW() {
		pit(null);
		w.put(POOL_EAST, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7));
		assertEquals(FluidTxns.Step.Kind.DONE, drain().kind());
		assertTrue(w.ticksIn(1, 0).contains(POOL_EAST), "chunk 1,0's W ticks the flow beside the drained source at x 15 (red: no W ticked it)");
		assertFalse(w.ticksIn(0, 0).contains(POOL_EAST));
	}

	// ------------------------------------------------------------------ P2-9: wait for the scoop's EFFECTS_DONE

	@Test
	void p2_9_theScoopStepWaitsWhileItsTxnIsOpen() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		assertEquals(FluidTxns.Step.Kind.DONE, drain().kind());
		env.okLeft = 1; // the scoop's prepare barrier passes, its L and R apply, its effects barrier refuses: the txn stays open, held
		boolean first = RegionFluids.scoopStep(l, st);
		assertFalse(first);
		TxnEntry t = open(FluidTxns.SCOOP);
		if (t == null) { // (red: no ledger seam; the scoop as if its R ran and its barrier refused)
			TxnCore.Started s = core.begin(FluidTxns.SCOOP, "scoop:" + FluidTxns.scoopKey(l), List.of(FluidTxns.resource(l)), null);
			core.plan(s.entry(), Effect.of("region.scooped", dev.larattalabs.architect.txn.EffectClass.R).data("region", "t5fx").data("rid", 0).data("lava", 0)
				.data("grates", 0));
			core.persist(s.entry());
			st.scooped = s.entry().id;
		}
		assertNotNull(st.scooped, "the R ran before the barrier");
		assertFalse(RegionFluids.scoopStep(l, st), "scooped is no completion: the txn is not EFFECTS_DONE (red: true)");
		env.okLeft = Integer.MAX_VALUE;
		core.open().forEach(core::drive);
		assertTrue(RegionFluids.scoopStep(l, st));
	}

	// ------------------------------------------------------------------ P2-10: the amount the ledger credited, kept with its key

	@Test
	void p2_10_theScoopKeepsWhatTheLedgerCreditedNeverThePlan() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		StockLedger led = new StockLedger();
		led.credit("seed", Map.of(StockLedger.BUCKET, 2), 1000, s -> 64); // two empty buckets only
		ledger = led;
		String key = FluidTxns.scoopKey(l);
		var into = method(dev.larattalabs.architect.site.Stockpiles.class, "scoopInto", StockLedger.class, String.class, int.class, int.class, int.class,
			java.util.function.ToIntFunction.class, Map.class);
		call(into, led, key, 10, 0, 1000, (java.util.function.ToIntFunction<String>) s -> 64, new TreeMap<String, Integer>());
		// the L's ledger save happened; a crash lost its answer before the R
		st.scoopCreditedNow = null;
		JsonObject sc = new JsonObject();
		sc.addProperty("owner", "steward");
		sc.addProperty("key", key);
		sc.addProperty("lava", 10);
		sc.addProperty("grates", 0);
		sc.addProperty("region", "t5fx");
		sc.addProperty("rid", 0);
		sc.addProperty("v", 2);
		JsonObject sr = new JsonObject();
		sr.addProperty("region", "t5fx");
		sr.addProperty("rid", 0);
		sr.addProperty("lava", 10);
		sr.addProperty("grates", 0);
		TxnEntry t = FluidsT5FFixTest.entry("tx-77", FluidTxns.SCOOP, List.of(FluidsT5FFixTest.eff(0, "pile.scoop", "L", sc), FluidsT5FFixTest.eff(1,
			"region.scooped", "R", sr)));
		Effect r = t.effects().get(1);
		FluidTxns.SCOOP_KIND.adapter(r).apply(t, r);
		assertEquals(2, st.scoopCredited.get("minecraft:lava_bucket").getAsInt(), "two buckets credited, not the ten planned (red: 10, planned)");
		assertFalse(st.scoopCredited.has("planned"));
	}

	// ------------------------------------------------------------------ P2-11: taken from the final receipts

	@Test
	void p2_11_takenIsReadFromTheFinalReceiptsAfterAReplay() throws Exception {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		env.crashAt = "drained"; // the drain's Ws and R applied, the barrier not passed
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) env::kill);
		try {
			drain();
		} catch (Crash expected) {
			// the crash
		}
		RegionFluids.save(l, st); // (its R had saved drained and taken 0)
		w.save(0, 0);
		w.lose(1, 0); // chunk 1,0's drain was never saved: C stands again, WROTE
		w.put(C, AIR); // the player buckets C before the replay
		restart();
		assertNull(open(FluidTxns.DRAIN), "the replay redid chunk 1,0 (h=1 now) and retired");
		assertTrue(RegionFluids.scoopStep(l, st), "the scoop: " + st.drainHeldAt);
		assertNotNull(st.taken);
		assertEquals(1, st.taken[2], "C taken: counted from the final receipts (red: the R's stale 0)");
		assertEquals(2, st.scoopCredited.get("minecraft:lava_bucket").getAsInt(), "A and B refunded; C is the player's");
	}

	// ------------------------------------------------------------------ P2-12: a resumed revision undo merges its fluids

	@Test
	void p2_12_aStageFinishedByItselfMergesItsFluidsToo() {
		var m = method(Revisions.class, "mergeAwaitedWith", JsonObject.class, String.class, JsonObject.class, java.util.function.UnaryOperator.class);
		JsonObject op = new JsonObject();
		JsonArray aw = new JsonArray();
		aw.add("fluids:rv2");
		op.add("awaited", aw);
		JsonObject snap = JsonParser.parseString("{\"refund\":{\"minecraft:cobblestone\":3}}").getAsJsonObject();
		JsonObject fx = JsonParser.parseString("{\"refund\":{\"minecraft:lava_bucket\":2},\"taken\":{\"minecraft:lava_bucket\":1},\"takenCells\":1}")
			.getAsJsonObject();
		var from = method(dev.larattalabs.architect.site.Groups.class, "withFluidsFrom", dev.larattalabs.architect.site.Groups.Removed.class, JsonObject.class);
		java.util.function.UnaryOperator<Object> fluids = r -> call(from, r, fx);
		assertTrue((Boolean) call(m, op, "fluids:rv2", snap, fluids));
		JsonObject agg = op.getAsJsonObject("result");
		assertEquals(2, agg.getAsJsonObject("refund").get("minecraft:lava_bucket").getAsInt(), "the scoop's refund joins the undo's aggregate");
		assertEquals(1, agg.get("fluidsTakenCells").getAsInt());
	}

	// ------------------------------------------------------------------ P2-13: a revision's rows frozen with its tombstone

	@Test
	void p2_13_anUndoneRevisionsRowsAreFrozen() {
		pit(null);
		RegionsImpl.Live x = new RegionsImpl.Live(l.rec(), l.ir(), world, 2, null, null);
		RegionFluids.Regional xs = new RegionFluids.Regional(st.bodies);
		xs.states.get("pit").state = "settled";
		RegionFluids.freezeRows(x, xs);
		assertTrue(l.rec().ext.get("architect_mc:fluidsUndone") instanceof JsonObject u && u.get("2") instanceof JsonArray a && !a.isEmpty(),
			"the revision's final rows kept in the region's record (red: only a REMOVING region froze its rows): " + l.rec().ext);
		RegionFluids.report(l, st);
		assertTrue(l.rec().ext.get("architect_mc:fluidsUndone") instanceof JsonObject, "the report never drops them");
	}

	// ------------------------------------------------------------------ P2-14: aliases after the receipt

	@Test
	void p2_14_fl5FiresAfterTheHeadsReceipt() {
		region(IR2, null);
		long pa = BlockPos.asLong(15, 60, 5), pb = BlockPos.asLong(16, 60, 5);
		for (long p : new long[] {pa, pb}) {
			w.put(p, LAVA);
			mark(p, "WROTE");
		}
		st.states.get("pa").before.put(pa, "minecraft:air");
		st.states.get("pb").before.put(pb, "minecraft:air");
		assertTrue(st.ordered);
		List<String> seen = new ArrayList<>();
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) p -> {
			if ("FL5".equals(p)) {
				TxnEntry t = open(FluidTxns.DRAIN);
				Effect head = t.effects().stream().filter(e -> "fluid.drain".equals(e.op()) && "pb".equals(e.data().get("body").getAsString()) && RegionFluids
					.inChunk(pb, chunk(e)[0], chunk(e)[1])).findFirst().orElseThrow();
				seen.add(w.hasReceipt(1, 0, head.key(t.id)) ? "receipt" : "none");
			}
		});
		drain();
		assertEquals(List.of("receipt"), seen, "FL5 (+save) saves the head's chunk with its receipt (red: before it)");
	}

	static int[] chunk(Effect e) {
		JsonArray c = e.data().getAsJsonArray("chunks").get(0).getAsJsonArray();
		return new int[] {c.get(0).getAsInt(), c.get(1).getAsInt()};
	}

	// ------------------------------------------------------------------ drain then scoop through a real TxnCore, a crash at each step

	@Test
	void drainThenScoopThroughTheCore_aCrashAtEachStep_conservation() throws Exception {
		Path root = world;
		// (round 2) a second crash armed during each recovery, and the ledger reloaded from its saved snapshot at every restart
		Map<String, String> second = new java.util.LinkedHashMap<>();
		second.put("drain", "drained");
		second.put("barrier:effects", "scoop");
		second.put("drained", "scoop");
		second.put("effects", "scooped");
		second.put("scoop", "scooped");
		second.put("scooped", null);
		second.put(null, null);
		for (var pt : second.entrySet()) {
			String at = pt.getKey(), again = pt.getValue();
			tearDown();
			setUp();
			world = java.nio.file.Files.createDirectories(root.resolve(String.valueOf(at).replace(':', '_'))); // (a fresh world per crash point)
			pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
			w.put(A, AIR); // the player took A before the removal: it is theirs (3 charged = 2 refunded + 1 held)
			w.saveAll();
			int buckets = ledger.stock(StockLedger.BUCKET);
			env.crashAt = at;
			setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) env::kill);
			try {
				drain();
				if (!RegionFluids.needsDrain(l, st)) {
					RegionFluids.scoopStep(l, st);
				}
			} catch (Crash expected) {
				// a bare crash: the chunks as last saved
			}
			if (at != null) {
				assertNull(env.crashAt, at + ": the crash point was reached");
				env.crashAt = again; // the second crash, during the recovery (the core's replay at its start, or the steps after it)
				try {
					crashRestart();
					recoverLoop();
				} catch (Crash expected) {
					// crashed again mid-recovery
				}
				if (again != null) {
					assertNull(env.crashAt, at + " then " + again + ": the second crash point was reached during recovery");
					crashRestart();
				}
			}
			recoverLoop();
			assertTrue(RegionFluids.scoopStep(l, st), at + ": the scoop done");
			int lava = ledger.stock("minecraft:lava_bucket");
			assertEquals(2, lava, at + ": refunded exactly once: B and C");
			assertEquals(buckets - 2, ledger.stock(StockLedger.BUCKET), at + ": two empty buckets became lava buckets");
			assertEquals(1, st.taken[0], at + ": A reported taken");
			for (long p : new long[] {A, B, C}) {
				assertNull(markName(p), at + ": no mark of R left after the drain");
			}
			assertEquals(2, st.scoopCredited.get("minecraft:lava_bucket").getAsInt(), at + ": what the ledger credited");
			assertEquals(Map.of("minecraft:lava_bucket", 2), ledger.creditedAmount(FluidTxns.scoopKey(l)), at + ": the credited amount survives the reload");
		}
	}

	/** A bare crash: every chunk as the last barrier (or the setup) saved it; then a restart (the record, the core, the ledger from disk). */
	void crashRestart() throws Exception {
		for (String id : new String[] {"pit", "pool"}) {
			for (long ck : RegionFluids.drainChunksOf(st, st.body(id))) {
				w.lose((int) (ck >> 32), (int) ck);
			}
		}
		restart();
	}

	/** gateOne's order after a start: the drain until it retired, then the scoop, each driven. */
	void recoverLoop() {
		for (int i = 0; i < 6 && (st.drainTxn == null || st.scooped == null || open(FluidTxns.SCOOP) != null); i++) {
			if (RegionFluids.needsDrain(l, st)) {
				drain();
			} else {
				RegionFluids.scoopStep(l, st);
			}
			core.open().forEach(core::drive);
		}
	}

	// ================================================================== round 2 (fix-check of 829658b8: findings 2-5 and the test gaps)

	/** A pool-only record: one water source at x 15 (chunk 0,0), its east neighbour in chunk 1,0, nothing of it planned in 1,0. */
	static final String IR_POOL = "{\"parts\":[{\"id\":\"pool\",\"stage\":\"fluids\",\"ops\":[{\"op\":\"fluid\",\"id\":\"pool\",\"part\":\"p\",\"fluid\":\"water\","
		+ "\"level\":60,\"cells\":[[15,9,60,60]],\"shell\":[[14,9,59,60]],\"settleTicks\":35}]}]}";

	// ------------------------------------------------------------------ finding 2: legacy drain behaviour by saved schema, not chunk count

	@Test
	void r2_f2_aLegacySingleChunkHoldBeforeAdoptionDrainsItsSourcesAsItDid() throws Exception {
		region(IR_POOL, null);
		st.prov = false; // a record saved before T5F: no provenance, no marks (its adoption comes later, from the tick)
		w.put(POOL, WATER);
		st.states.get("pool").before.put(POOL, "minecraft:air");
		st.states.get("pool").state = "written";
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
		// a held drain planned by 8cT (one chunk [0,0]: no schema marker, no closure), its intent durable, a crash before it applied
		TxnCore.Started s = core.begin(FluidTxns.DRAIN, "fluid-drain:" + rec + "/held:pool", List.of(FluidTxns.resource(l)), null);
		JsonArray one = new JsonArray();
		JsonArray xz = new JsonArray();
		xz.add(0);
		xz.add(0);
		one.add(xz);
		core.plan(s.entry(), Effect.of("fluid.hold", dev.larattalabs.architect.txn.EffectClass.W).data("body", "pool").data("region", "t5fx").data("rid", 0)
			.data("dim", "minecraft:overworld").data("chunks", one));
		core.plan(s.entry(), Effect.of("fluid.held", dev.larattalabs.architect.txn.EffectClass.R).data("body", "pool").data("why", "uncontained").data("reason",
			"TEST legacy").data("at", new JsonArray()).data("region", "t5fx").data("rid", 0));
		assertEquals(DurableFile.Outcome.OK, core.persist(s.entry()));
		env.crashAt = "decided"; // decided and durable, a crash before its W applied
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) env::kill);
		try {
			core.drive(s.entry());
		} catch (Crash expected) {
			// the crash
		}
		assertNull(env.crashAt, "the decided point was reached");
		assertEquals(WATER, w.get(POOL));
		restart();
		assertFalse(st.prov, "recovered before its adoption");
		assertNull(open(FluidTxns.DRAIN), "the legacy hold replayed and retired");
		assertEquals(AIR, w.get(POOL), "the old operation's semantics: its source drained (red: a DrainCtx with no marks admits nothing, the source stays "
			+ "while a receipt says drained)");
		assertEquals("drained", st.states.get("pool").state);
	}

	@Test
	void r2_f2_everyPlannedRecordWCarriesTheSchemaMarker() {
		pit(null);
		env.okLeft = 1; // the effects barrier refuses: the intent stays open to read
		FluidTxns.hold(l, st, st.body("pool"), "uncontained", "TEST", List.of());
		TxnEntry t = open(FluidTxns.DRAIN);
		assertNotNull(t);
		for (Effect e : t.effects()) {
			assertEquals("fluid.hold".equals(e.op()), e.data().has("pc"), e.op() + ": the marker on every W record() plans, never on the R");
		}
	}

	// ------------------------------------------------------------------ findings 3 and 4: the escape's observed cells and every destination chunk

	static final long AT1 = BlockPos.asLong(20, 60, 5), AT2 = BlockPos.asLong(48, 60, 5), AT2_WEST = BlockPos.asLong(47, 60, 5);

	@Test
	void r2_f3_anEscapesObservedCellsAreFrozenIntoItsWorkAndFootprint() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		BlockState flow = RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.LAVA, 6);
		w.put(AT1, flow); // in chunk 1,0 (planned: C is there), outside the pit's cells, spill, watch and predictions
		w.put(AT2, flow); // in chunk 3,0 (no declared work there)
		w.put(AT2_WEST, flow); // its neighbour in chunk 2,0
		assertEquals(FluidTxns.Step.Kind.DONE, FluidTxns.escape(l, st, st.body("pit"), "escaped", "escaped", List.of(new long[] {20, 60, 5}, new long[] {48, 60,
			5})).kind());
		assertEquals(AIR, w.get(AT1), "the census-named cell in a planned chunk is the W's work (red: only escapedCells and predictions were candidates)");
		assertEquals(AIR, w.get(AT2), "the census-named cell in an unplanned chunk gets its own W (red: no W for chunk 3,0)");
		assertTrue(w.ticksIn(2, 0).contains(AT2_WEST), "the destination tick beside it is chunk 2,0's W (red: no W there)");
		assertTrue(st.states.get("pit").escapedCells.contains(AT2), "the R records them escaped, as before");
	}

	@Test
	void r2_f4_aHeldBodysBorderTickIsPlannedInItsDestinationChunk() {
		region(IR_POOL, null);
		w.put(POOL, WATER);
		mark(POOL, "WROTE");
		st.states.get("pool").before.put(POOL, "minecraft:air");
		st.states.get("pool").state = "written";
		w.put(POOL_EAST, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7));
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
		assertEquals(FluidTxns.Step.Kind.DONE, FluidTxns.hold(l, st, st.body("pool"), "uncontained", "TEST", List.of()).kind());
		assertEquals(AIR, w.get(POOL));
		assertTrue(w.ticksIn(1, 0).contains(POOL_EAST), "the flow at x 16 is ticked by chunk 1,0's W (red: drainChunks(st) plans chunk 0,0 only)");
	}

	// ------------------------------------------------------------------ finding 5: revision rows durable before completion

	@Test
	void r2_f5_aRevisionsDoneWaitsForItsRowsOnDisk() throws Exception {
		pit(null);
		RegionsImpl.Live x = new RegionsImpl.Live(l.rec(), l.ir(), world, 2, null, null);
		RegionFluids.Regional xs = new RegionFluids.Regional(st.bodies);
		xs.states.get("pit").state = "settled";
		xs.removal = "drained";
		assertTrue(RegionFluids.save(x, xs));
		var saveDone = method(RegionFluids.class, "saveDone", RegionsImpl.Live.class, RegionFluids.Regional.class);
		java.nio.file.Path regionJson = RegionStore.region(world, "t5fx").resolve("region.json");
		try {
			RegionStore.failNext = "region.json"; // the region record's ext save refused (sticky); fluids-rv2.json still saves
			RegionStore.failSticky = true;
			assertFalse((Boolean) call(saveDone, x, xs), "done waits for the frozen rows on disk (red: the ext save's answer ignored)");
			assertEquals("drained", xs.removal, "rolled back in memory");
			RegionFluids.forget(null);
			assertEquals("drained", RegionFluids.of(x).removal, "done is not on disk while the rows are not (red: a crash at FL3x leaves done without rows)");
		} finally {
			RegionStore.failNext = null;
			RegionStore.failSticky = false;
		}
		xs = RegionFluids.of(x);
		assertTrue((Boolean) call(saveDone, x, xs), "the refusal cleared: the rows, then done");
		RegionFluids.forget(null);
		assertEquals("done", RegionFluids.of(x).removal);
		JsonObject disk = RegionStore.readJson(regionJson);
		assertTrue(disk.getAsJsonObject("ext").get("architect_mc:fluidsUndone") instanceof JsonObject u && u.get("2") instanceof JsonArray a && !a.isEmpty(),
			"the revision's rows on disk, before its done: " + disk.get("ext"));
	}

	/** (round 2) A call-site pin: a method's body in its source file (the call sites below need a live server; the behaviour is the unit's). */
	static String body(String file, String signature) throws Exception {
		String s = java.nio.file.Files.readString(Path.of("src/main/java/dev/larattalabs/architect/region/" + file));
		int i = s.indexOf(signature);
		assertTrue(i >= 0, "missing " + signature);
		int depth = 0;
		for (int k = s.indexOf('{', i); k < s.length(); k++) {
			char c = s.charAt(k);
			if (c == '{') {
				depth++;
			} else if (c == '}' && --depth == 0) {
				return s.substring(i, k + 1);
			}
		}
		throw new AssertionError("unbalanced " + signature);
	}

	@Test
	void r2_f5_pin_bothRemovalGatesCompleteThroughSaveDone() throws Exception {
		for (String sig : new String[] {"private static boolean gateOne(", "static boolean gateFlowing("}) {
			String b = body("RegionFluids.java", sig);
			assertTrue(b.contains("if (!saveDone(l, st))"), sig + " completes through saveDone (rows confirmed, then done)");
			assertFalse(b.contains("st.removal = \"done\""), sig + " never sets done itself (red: the inline done with freezeRows' answer ignored)");
			assertFalse(b.contains("freezeRows("), sig + ": no direct freezeRows");
		}
	}

	// ------------------------------------------------------------------ test gaps (the fix-check's list)

	/** P1-6 at its call site: gateFlowing's raw restart drain runs only under restartRedrains (a record without receipts); the predicate is p1_6's. */
	@Test
	void r2_gap_p1_6_pin_gateFlowingRedrainsOnlyUnderTheLegacyPredicate() throws Exception {
		String b = body("RegionFluids.java", "static boolean gateFlowing(");
		assertEquals(1, b.split("drainSourcesAll\\(", -1).length - 1, "one raw restart drain in gateFlowing");
		int g = b.indexOf("if (restartRedrains(st)) {");
		assertTrue(g >= 0, "the raw drain is guarded by restartRedrains (red: the 8c guard `restoring && !redrained` alone)");
		String block = b.substring(g, g + body2(b.substring(g)).length());
		assertTrue(block.contains("drainSourcesAll("), "the raw drain is inside that guard");
		assertTrue(b.contains("&& !restartRedrains(st)) {\n\t\t\tst.redrained = true;"), "a T5Fc record is marked redrained without draining");
	}

	static String body2(String s) {
		int depth = 0;
		for (int k = s.indexOf('{'); k < s.length(); k++) {
			char c = s.charAt(k);
			if (c == '{') {
				depth++;
			} else if (c == '}' && --depth == 0) {
				return s.substring(0, k + 1);
			}
		}
		throw new AssertionError("unbalanced");
	}

	/** P2-12 through the production merge: the driver's own call (mergeFinishedStage), with the fluids hook the server installs. */
	@Test
	void r2_gap_p2_12_theDriversMergeOfAStageFinishedByItselfCarriesItsFluids() throws Exception {
		JsonObject fx = JsonParser.parseString("{\"refund\":{\"minecraft:lava_bucket\":2},\"taken\":{\"minecraft:lava_bucket\":1},\"takenCells\":1}")
			.getAsJsonObject();
		dev.larattalabs.architect.site.Groups.FLUIDS_EXTRAS = (s, g, stage) -> "g1".equals(g) && "fluids:rv2".equals(stage) ? fx : null;
		JsonObject op = new JsonObject();
		JsonArray aw = new JsonArray();
		aw.add("fluids:rv2");
		op.add("awaited", aw);
		JsonObject snap = JsonParser.parseString("{\"refund\":{\"minecraft:cobblestone\":3}}").getAsJsonObject();
		var m = method(Revisions.class, "mergeFinishedStage", net.minecraft.server.MinecraftServer.class, String.class, JsonObject.class, String.class,
			JsonObject.class);
		assertTrue((Boolean) call(m, null, "g1", op, "fluids:rv2", snap));
		JsonObject agg = op.getAsJsonObject("result");
		assertEquals(2, agg.getAsJsonObject("refund").get("minecraft:lava_bucket").getAsInt(), "the scoop's refund joins the aggregate (red: identity merge)");
		assertEquals(1, agg.get("fluidsTakenCells").getAsInt());
		String drv = java.nio.file.Files.readString(Path.of("src/main/java/dev/larattalabs/architect/region/Revisions.java"));
		assertTrue(drv.contains("if (mergeFinishedStage(s, rec.groupId, op, st,"), "the undo driver merges through it (pin)");
		assertEquals(1, drv.split("mergeAwaitedWith\\(", -1).length - 3, "no other caller of mergeAwaitedWith (its definition, mergeAwaited's and "
			+ "mergeFinishedStage's call only)");
	}

	/** The stray pass's EFFECTS_DONE wait (P2-9's second half): strayOpen while the stray txn's R saved and its barrier did not pass. */
	@Test
	void r2_gap_p2_9_theStrayPassWaitsForItsOpenTxn() throws Exception {
		region(IR_POOL, null);
		st.states.get("pool").before.put(POOL, "minecraft:air");
		st.states.get("pool").state = "drained";
		st.removal = "restoring";
		st.strayChunks = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(new long[] {ChunkPos.pack(0, 0)});
		assertTrue(RegionFluids.save(l, st));
		env.okLeft = 1; // the stray txn's W and R apply (strayChunks saved empty), its effects barrier refuses
		FluidTxns.stray(l, st, "g1", List.of(ChunkPos.pack(0, 0)));
		assertTrue(st.strayChunks.isEmpty(), "the R saved the chunks left: none");
		assertTrue(FluidTxns.strayOpen(l), "its txn is open: no done yet (red: the empty list read as the pass finished)");
		env.okLeft = Integer.MAX_VALUE;
		core.open().forEach(core::drive);
		assertFalse(FluidTxns.strayOpen(l));
		String b = body("RegionFluids.java", "static boolean gateFlowing(");
		int guard = b.indexOf("if (FluidTxns.strayOpen(l)) {");
		assertTrue(guard >= 0 && guard < b.indexOf("saveDone(l, st)"), "gateFlowing waits on it before done (pin)");
	}

	/** FL9 after the first stray W's receipt (P2-14), on the unit's world (strayChunk reads and writes through FluidWorld now). */
	@Test
	void r2_gap_p2_14_fl9FiresAfterTheFirstStrayReceipt() throws Exception {
		region(IR_POOL, null);
		st.states.get("pool").before.put(POOL, "minecraft:air");
		st.states.get("pool").state = "drained";
		st.removal = "restoring";
		long west = BlockPos.asLong(14, 60, 9);
		w.put(west, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7)); // the dying flow beside the drained source
		w.put(POOL_EAST, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7));
		List<Long> chunks = List.of(ChunkPos.pack(0, 0), ChunkPos.pack(1, 0));
		st.strayChunks = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(chunks.stream().mapToLong(Long::longValue).toArray());
		assertTrue(RegionFluids.save(l, st));
		List<String> seen = new ArrayList<>();
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) p -> {
			if ("FL9".equals(p)) {
				TxnEntry t = open(FluidTxns.STRAY);
				Effect first = t.effects().get(0);
				seen.add(w.hasReceipt(chunk(first)[0], chunk(first)[1], first.key(t.id)) ? "receipt" : "none");
			}
		});
		assertEquals(FluidTxns.Step.Kind.DONE, FluidTxns.stray(l, st, "g1", chunks).kind());
		assertEquals(List.of("receipt"), seen, "FL9 (+save) holds the first stray chunk with its receipt (red: before it)");
		assertEquals(AIR, w.get(west), "the stray flow in chunk 0,0 restored");
		assertEquals(AIR, w.get(POOL_EAST), "and in chunk 1,0, by its own W");
	}

	// a river head at x 15 (chunk 0,0), its current predicted west to x 14 and east across the border to x 16, 17 (chunk 1,0)
	static final String IR_RIVER = "{\"parts\":[{\"id\":\"rv\",\"stage\":\"fluids\",\"ops\":[{\"op\":\"fluid\",\"id\":\"rv\",\"part\":\"r\",\"fluid\":\"water\","
		+ "\"level\":70,\"cells\":[[15,5,70,70]],\"predicted\":[[14,70,5,1],[16,70,5,1],[17,70,5,2]],\"settleTicks\":60,\"flow\":\"current\"}]}]}";

	/** P2-7's original window: a flowing escape's frozen abort work spans two chunks; each W writes only its own (a crash between them). */
	@Test
	void r2_gap_p2_7_aFlowingEscapesFrozenAbortWritesOnlyItsChunk() throws Exception {
		RegionFluids.testFlowing = true;
		region(IR_RIVER, null);
		long head = BlockPos.asLong(15, 70, 5), w14 = BlockPos.asLong(14, 70, 5), e16 = BlockPos.asLong(16, 70, 5), e17 = BlockPos.asLong(17, 70, 5);
		w.put(head, WATER);
		mark(head, "WROTE");
		w.put(w14, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7));
		w.put(e16, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7));
		w.put(e17, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 6));
		st.states.get("rv").before.put(head, "minecraft:air");
		st.states.get("rv").state = "written";
		assertTrue(st.flowingRegion());
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
		List<String> afterFirst = new ArrayList<>();
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) p -> {
			if (p.endsWith("fluid.drain:drain") && afterFirst.isEmpty()) {
				afterFirst.add(w.get(w14).isAir() + "," + w.get(e16).isAir() + "," + w.get(e17).isAir());
				env.kill(p);
			}
		});
		env.crashAt = "drain"; // a crash right after the first W (chunk 0,0) and its receipt
		try {
			FluidTxns.escape(l, st, st.body("rv"), "escaped", "escaped", List.of(new long[] {17, 70, 5}));
		} catch (Crash expected) {
			// the crash
		}
		TxnEntry t = core.open().stream().filter(x -> FluidTxns.DRAIN.equals(x.kind)).findFirst().orElse(null);
		assertNotNull(t, "the escape's intent is open");
		Map<String, Integer> workPerChunk = new TreeMap<>();
		for (Effect e : t.effects()) {
			if ("fluid.escape".equals(e.op())) {
				assertTrue(e.data().getAsJsonArray("abort").contains(new com.google.gson.JsonPrimitive("rv")), "the river is aborted, not drained");
				int[] c = chunk(e);
				for (var x : e.data().getAsJsonArray("work")) {
					long p = x.getAsJsonArray().get(0).getAsLong();
					assertTrue(RegionFluids.inChunk(p, c[0], c[1]), "each W carries only its own chunk's frozen work");
				}
				workPerChunk.put(c[0] + "," + c[1], e.data().getAsJsonArray("work").size());
			}
		}
		assertTrue(workPerChunk.getOrDefault("0,0", 0) > 0 && workPerChunk.getOrDefault("1,0", 0) > 0, "work frozen in two chunks: " + workPerChunk);
		assertEquals(List.of("true,false,false"), afterFirst, "chunk 0,0's W took x 14 only; chunk 1,0's flow untouched (red: the unfiltered stray work "
			+ "wrote both chunks under one chunk's receipt)");
		w.lose(1, 0); // chunk 1,0 was never saved: the crash loses nothing of it (it was not written)
		w.save(0, 0);
		restart();
		assertNull(open(FluidTxns.DRAIN), "the replay applied chunk 1,0's W from its frozen work and retired");
		assertEquals(AIR, w.get(head));
		assertEquals(AIR, w.get(e16));
		assertEquals(AIR, w.get(e17));
	}

	/**
	 * The known risk stated in the fix round: a paid cell another entry holds on top. The drain leaves it standing (the undo hands it down to
	 * that entry as its before); it is neither refunded nor counted taken; its mark goes with the receipt. Conservation: refunded 2 + the
	 * standing cell 1 == charged 3: no mint (no refund for it), no loss (the lava stays in the world under the other entry's block).
	 */
	@Test
	void r2_gap_aCellHeldOnTopByAnotherEntryIsNeitherMintedNorLost() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		FluidTxns.testHeld = p -> p == A;
		assertEquals(FluidTxns.Step.Kind.DONE, drain().kind());
		assertEquals(LAVA, w.get(A), "the held cell stands: the undo hands it down to the entry on top (its before: this lava)");
		assertEquals(AIR, w.get(B));
		assertEquals(AIR, w.get(C));
		assertNull(markName(A), "no mark of R left after the drain");
		int[] s = sum();
		assertEquals(2, s[0], "refunded B and C only: no refund for the cell still in the world (no mint)");
		int[] tk = FluidTxns.takenSum(st, w);
		assertEquals(0, tk[0], "not reported taken");
		assertEquals(3, s[0] + 1, "conserved: 2 refunded + 1 standing == 3 charged");
	}

	/** (round 2, t5-drain-mixed's halt) TX:fluid.drain:lavadone:<cx>.<cz> after the chunk's last lava drain W and its receipt. */
	@Test
	void r2_mixedHalt_lavadoneFiresAfterTheChunksLastLavaW() {
		pit("{\"on\":true,\"chargedAt\":5,\"chargedBodies\":[\"pit\"]}");
		List<String> seen = new ArrayList<>();
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) p -> {
			if (p.startsWith("TX:fluid.drain:lavadone:")) {
				String[] c = p.substring("TX:fluid.drain:lavadone:".length()).split("\\.");
				int cx = Integer.parseInt(c[0]);
				boolean drained = (cx == 0 ? w.get(A).isAir() && w.get(B).isAir() : w.get(C).isAir());
				seen.add(p + (drained ? ":drained" : ":standing"));
			}
		});
		assertEquals(FluidTxns.Step.Kind.DONE, drain().kind());
		assertEquals(List.of("TX:fluid.drain:lavadone:0.0:drained", "TX:fluid.drain:lavadone:1.0:drained"), seen.stream().sorted().toList());
	}

	// ------------------------------------------------------------------ the core's environment

	/** A crash: an Error, so the core's own catch of an effect's refusal never swallows it. */
	// ================================================================== round 3 (irr-ingame-smoke item 4: a breach's flow across a chunk border)

	/**
	 * An irrigation source at x 13 (chunk 0,0) of lot f (x 8..15, z 6..12, floor 60); a player broke its east side, and the breach's flow runs
	 * east at y 60, z 9: x 14 and 15 in chunk 0,0, x 16 and 17 in chunk 1,0.
	 */
	static final String IR_IRR = "{\"parts\":[{\"id\":\"pool\",\"stage\":\"fluids\",\"ops\":[{\"op\":\"fluid\",\"id\":\"pool\",\"part\":\"p\",\"fluid\":\"water\","
		+ "\"level\":60,\"cells\":[[13,9,60,60]],\"shell\":[[12,9,59,60]],\"settleTicks\":35}]}],\"lots\":[{\"id\":\"f\",\"box\":{\"minX\":8,\"minZ\":6,"
		+ "\"maxX\":15,\"maxZ\":12},\"floorY\":60,\"irrigation\":{\"bodies\":[\"pool\"]}}]}";
	static final long IRR_SRC = BlockPos.asLong(13, 60, 9);
	static final long[] BREACH = {BlockPos.asLong(14, 60, 9), BlockPos.asLong(15, 60, 9), BlockPos.asLong(16, 60, 9), BlockPos.asLong(17, 60, 9)};

	/** The irrigation source written and settled, then its breach's flow standing (levels 1 to 4 east of it); every chunk saved. */
	void breach() {
		region(IR_IRR, null);
		assertNotNull(st.irrigation.get("pool"), "the IR's lot names the pool an irrigation body");
		w.put(IRR_SRC, WATER);
		mark(IRR_SRC, "WROTE");
		st.states.get("pool").before.put(IRR_SRC, "minecraft:air");
		st.states.get("pool").state = "settled";
		for (int i = 0; i < BREACH.length; i++) {
			w.put(BREACH[i], RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7 - i));
		}
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
	}

	@Test
	void r3_item4_aBreachsFlowAcrossAChunkBorderIsTakenBackByTheRemovalDrain() {
		breach();
		for (long p : BREACH) {
			assertFalse(st.body("pool").predicted.containsKey(p), "a breach cell is no predicted cell (the stray pass would take it anyway)");
		}
		assertEquals(FluidTxns.Step.Kind.DONE, drain().kind());
		assertEquals(AIR, w.get(IRR_SRC));
		for (long p : BREACH) {
			assertEquals(AIR, w.get(p), "breach cell " + BlockPos.of(p) + " taken back (red: chunk 1,0's W judged the breach after chunk 0,0's W drained "
				+ "the source and the flow joining it: the rest was no longer reached)");
		}
	}

	@Test
	void r3_item4_theBreachIsFrozenInTheIntentAndALostChunkReplaysIt() throws Exception {
		breach();
		boolean[] crashed = {false};
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) p -> {
			if (!crashed[0] && p.endsWith("fluid.drain:drain") && w.get(IRR_SRC) == AIR) {
				crashed[0] = true;
				w.save(0, 0); // chunk 0,0's W (the source and x 14, 15) durable with its receipt; chunk 1,0 lost
				throw new Crash(p);
			}
		});
		try {
			drain();
		} catch (Crash expected) {
			// the crash after chunk 0,0's W
		}
		assertTrue(crashed[0], "the crash after chunk 0,0's W was reached");
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", null);
		w.lose(1, 0);
		assertEquals(RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 5), w.get(BREACH[2]), "chunk 1,0 as saved: the flow stands");
		restart();
		for (int i = 0; i < 4 && (RegionFluids.needsDrain(l, st) || !core.open().isEmpty()); i++) {
			if (RegionFluids.needsDrain(l, st) && core.open().isEmpty()) {
				drain();
			}
			core.open().forEach(core::drive);
		}
		for (long p : BREACH) {
			assertEquals(AIR, w.get(p), "breach cell " + BlockPos.of(p) + " taken back by the replay (red: the replay judged the breach again, with the "
				+ "source gone)");
		}
	}

	@Test
	void r3_item4_anEscapeDrainOfAnIrrigationBodyTakesItsBreachAcrossTheBorderToo() {
		breach();
		assertEquals(FluidTxns.Step.Kind.DONE, FluidTxns.escape(l, st, st.body("pool"), "unsettled", "unsettled", List.of()).kind());
		for (long p : BREACH) {
			assertEquals(AIR, w.get(p), "breach cell " + BlockPos.of(p) + " taken back by the escape's Ws (red: judged in each W, as the removal's)");
		}
	}

	// ------------------------------------------------------------------ round 3, P2 1 and 2 (fix-check of 410aa668)

	/**
	 * A river head at x 13 (chunk 0,0), its current predicted west to x 12: its geometry ends at x 13, its watch box (grown 2) at x 15. Its
	 * flow runs east past the geometry: x 14 (7) and 15 (6) inside the box, x 16 (1, chunk 1,0) outside it.
	 */
	static final String IR_RIVER2 = "{\"parts\":[{\"id\":\"rv\",\"stage\":\"fluids\",\"ops\":[{\"op\":\"fluid\",\"id\":\"rv\",\"part\":\"r\",\"fluid\":\"water\","
		+ "\"level\":70,\"cells\":[[13,5,70,70]],\"predicted\":[[12,70,5,1]],\"settleTicks\":60,\"flow\":\"current\"}]}]}";
	static final long RV_HEAD = BlockPos.asLong(13, 70, 5), RV14 = BlockPos.asLong(14, 70, 5), RV15 = BlockPos.asLong(15, 70, 5), RV16 = BlockPos.asLong(16, 70, 5);

	void river2() {
		RegionFluids.testFlowing = true;
		region(IR_RIVER2, null);
		w.put(RV_HEAD, WATER);
		mark(RV_HEAD, "WROTE");
		st.states.get("rv").before.put(RV_HEAD, "minecraft:air");
		st.states.get("rv").state = "written";
		assertTrue(st.flowingRegion());
	}

	/** P2 1: a census-named cell that only a player's water feeds is no stray of the body's: the abort leaves it (its attribution, not a dry 0). */
	@Test
	void r3_p2_1_anObservedCellFedOnlyByAPlayersSourceIsNotDried() {
		river2();
		long x = BlockPos.asLong(20, 70, 5), src = BlockPos.asLong(21, 70, 5);
		w.put(src, WATER);
		w.playerPlaced.add(src); // the player's source, never the region's
		BlockState fed = RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7);
		w.put(x, fed); // undeclared: outside the river's cells, predictions and watch box; the census names it escaped
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
		assertEquals(FluidTxns.Step.Kind.DONE, FluidTxns.escape(l, st, st.body("rv"), "escaped", "escaped", List.of(new long[] {20, 70, 5})).kind());
		assertEquals(AIR, w.get(RV_HEAD), "the river aborted");
		assertEquals(WATER, w.get(src), "the player's source stands");
		assertEquals(fed, w.get(x), "the cell the player's source feeds keeps its water (red: appended to the abort's work with target 0, dried)");
	}

	/** P2 1, the other half: a census-named cell of the river's own flow (no foreign feeder) outside its watch box is still taken by the abort. */
	@Test
	void r3_p2_1_anObservedCellOfTheBodysOwnFlowIsStillTakenByTheAbort() {
		river2();
		long x = BlockPos.asLong(20, 70, 5);
		w.put(x, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7)); // a lone flowing cell, nothing feeds it now
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
		assertEquals(FluidTxns.Step.Kind.DONE, FluidTxns.escape(l, st, st.body("rv"), "escaped", "escaped", List.of(new long[] {20, 70, 5})).kind());
		assertEquals(AIR, w.get(x), "the census-named cell is attributed to the river and taken (red: neither seeded nor appended, it stays)");
	}

	/** P2 2: the abort's work past the geometry (x 15) has its destination tick at x 16 in chunk 1,0, also when chunk 1,0 is lost and replayed. */
	@Test
	void r3_p2_2_aLostDestinationChunkReplaysTheTickOfWorkPastTheGeometry() throws Exception {
		river2();
		w.put(RV14, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 7));
		w.put(RV15, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 6));
		w.put(RV16, RegionFluids.flowingState(net.minecraft.world.level.material.Fluids.WATER, 1)); // (its last cell: 1, so no foreign-only level reaches back)
		assertTrue(RegionFluids.save(l, st));
		w.saveAll();
		boolean[] crashed = {false};
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", (java.util.function.Consumer<String>) p -> {
			if (!crashed[0] && p.endsWith("fluid.drain:drain") && w.get(RV15).isAir()) {
				crashed[0] = true;
				w.save(0, 0); // chunk 0,0's W (the head, x 14 and 15) durable with its receipt
				throw new Crash(p);
			}
		});
		try {
			FluidTxns.escape(l, st, st.body("rv"), "unsettled", "unsettled", List.of());
		} catch (Crash expected) {
			// the crash after chunk 0,0's W
		}
		assertTrue(crashed[0], "the crash after chunk 0,0's W was reached");
		setStatic(dev.larattalabs.architect.journal.WorldJournal.class, "killProbe", null);
		TxnEntry t = open(FluidTxns.DRAIN);
		assertNotNull(t, "the escape's intent is open");
		boolean planned = t.effects().stream().anyMatch(e -> "fluid.escape".equals(e.op()) && chunk(e)[0] == 1 && chunk(e)[1] == 0);
		assertTrue(planned, "chunk 1,0 has a W (the work's destination chunk)");
		w.lose(1, 0); // chunk 1,0 lost: its ticks with it
		assertFalse(w.ticksIn(1, 0).contains(RV16));
		restart();
		core.open().forEach(core::drive);
		assertNull(open(FluidTxns.DRAIN), "the replay retired the escape");
		assertEquals(AIR, w.get(RV15), "the work past the geometry written");
		assertTrue(w.ticksIn(1, 0).contains(RV16), "the residual flow at x 16 is ticked by chunk 1,0's replayed W (red: its ticks came from the body's "
			+ "geometry and esc only, and x 15 is neither)");
	}

	static final class Crash extends Error {
		Crash(String at) {
			super("TEST crash at " + at);
		}
	}

	static final class Env implements TxnEnv {
		JsonObject disk;
		/** Barriers that pass before the rest are refused (MAX: every one passes). */
		int okLeft = Integer.MAX_VALUE;
		String crashAt;
		/** What a passed barrier makes durable (the world's chunks). */
		Runnable onBarrier = () -> {
		};
		/** Run at every kill point before any crash (the ledger's confirmed save). */
		Runnable onKill = () -> {
		};

		@Override
		public TxnStore store() {
			return new TxnStore() {
				@Override
				public DurableFile.Outcome write(JsonObject doc) {
					disk = doc.deepCopy();
					return DurableFile.Outcome.OK;
				}

				@Override
				public DurableFile.Outcome confirm() {
					return DurableFile.Outcome.OK;
				}

				@Override
				public boolean inDoubt() {
					return false;
				}
			};
		}

		@Override
		public Barrier barrier() {
			if (okLeft <= 0) {
				return Barrier.refused("TEST barrier refused");
			}
			if (okLeft != Integer.MAX_VALUE) {
				okLeft--;
			}
			onBarrier.run();
			return Barrier.ok(List.of());
		}

		@Override
		public boolean satisfied(Await a) {
			return true;
		}

		@Override
		public void kill(String point) {
			onKill.run();
			if (crashAt != null && point.endsWith(":" + crashAt)) {
				crashAt = null;
				throw new Crash(point);
			}
		}

		@Override
		public boolean emit(TxnEntry t, String event, JsonObject payload, boolean replayed) {
			return true;
		}

		@Override
		public long tick() {
			return 0;
		}

		@Override
		public long wall() {
			return 0;
		}
	}
}
