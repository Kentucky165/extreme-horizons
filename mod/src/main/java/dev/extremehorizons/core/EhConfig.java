package dev.extremehorizons.core;

import dev.extremehorizons.ExtremeHorizons;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.function.Consumer;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Settings, stored in {@code config/extremehorizons.properties}. Plain fields read on hot paths; every change goes
 * through {@link #set} so listeners (renderer, scheduler) can react.
 */
public final class EhConfig {
	private static final EhConfig INSTANCE = new EhConfig();

	/** master switch */
	public volatile boolean enabled = true;
	/** LOD radius in chunks (DH/SeedGen convention: 4096 chunks = 65536 blocks) */
	/**
	 * the farthest the LOD distance goes: 2^22 = 4,194,304 chunks = 67,108,864 blocks (R135: out to the whole world - the world
	 * border is 30 million blocks from the middle, 60 million across, so this reaches all of it from anywhere in it; the
	 * rings stop at the border). R124: 2^17 (the menu steps through powers of two)
	 */
	public static final int MAX_LOD_CHUNKS = 1 << 22;
	public volatile int lodDistanceChunks = 4096;
	/**
	 * the LOD distance in dimensions with a roof (the nether), when smaller: from inside its caverns nothing that far can
	 * be seen, and a 1024-tall Big Globe nether full of caverns is ~11k quads a node at every level (130M quads to 4096
	 * chunks - past the geometry arena, nodes failing and rebuilt over and over)
	 */
	public volatile int lodDistanceRoofChunks = 512;
	/** nodes per side of every level's square; voxel size on screen ~ 1000/(8*quality) px at 1440p. even, 8..80 (R84) */
	public volatile int quality = 32;
	public static final int MAX_QUALITY = 80;
	/**
	 * R138: how much of the CPU the mod's background work may use, 0-100 % (the settings' "Compute"): the CPU budget's
	 * size (CpuBudget.permitsFor) - 100 = 3/4 of the hardware threads (or cpuThreads), 0 = one thread at a time
	 */
	public volatile int compute = 100;
	/** generation + meshing worker threads (the pool; how many of them run at once is the compute budget) */
	public volatile int threads = Math.max(2, Runtime.getRuntime().availableProcessors() * 3 / 4 - 2);
	/** generate far terrain from the world seed (singleplayer) */
	public volatile boolean seedGeneration = true;
	/**
	 * singleplayer: around the player, build LOD data with the world's own generator (every world gen mod, exact
	 * trees and surface) instead of the fast seed approximation; never written to the world save
	 */
	public volatile boolean exactGeneration = true;
	/** how far exact generation reaches, in chunks; 0 = automatic (render distance + 32) */
	public volatile int exactRadiusChunks = 0;
	/** background threads computing at once, LOD building and exact generation together (0 = 3/4 of the cores); read at start */
	public volatile int cpuThreads = 0;
	/**
	 * frames the CPU may run ahead of the GPU (0 = off: the driver's own queue). When the GPU is the limit (shaderpacks)
	 * the driver lets the CPU queue several frames and then blocks it in bursts: frame times like 25, 25, 3, 3 ms, the
	 * world advancing unevenly while frames reach the screen evenly - judder. 1 keeps one frame queued and the waiting
	 * at the start of each frame, before its time is taken.
	 */
	public volatile int framePacing = 1;
	/** fps cap but GPU-bound: the game clock follows when the GPU finishes frames, not the cap's slots (PreciseLimiter) */
	public volatile boolean gpuPacedClock = true;
	/** chunk saves compressed on the worker threads, the region IO thread only writes them (ChunkPrecompress) */
	public volatile boolean parallelChunkCompression = true;
	/** harness: every packed chunk compared with the vanilla bytes on the IO thread */
	public volatile boolean debugChunkPackCheck = false;
	/**
	 * the server generates (and saves) the real chunks in a band beyond the view distance, out to pregenRadiusChunks,
	 * and the LODs there are built from them: exactly what loads later, tree for tree (predictions cannot be: the
	 * world's tree placement depends on the order chunks are generated in). Grows the world save like a pregen mod.
	 */
	public volatile boolean pregen = true;
	/**
	 * the pregen band in Big Globe worlds too: off by default. Their chunks are 2048 blocks tall; generating, lighting
	 * and saving the band (thousands of them) kept the GC busy for most of each second (1% lows 8 fps vs 140 without),
	 * and the far terrain there comes exact from Big Globe's own columns anyway
	 */
	public volatile boolean pregenBigGlobe = false;
	/**
	 * Sodium's staging-buffer fence checks answered from the frame pacer instead of the driver (SodiumFenceMixin): its
	 * per-frame glGetSynci waits out NVIDIA's driver backlog (15-28 ms in profiles). Normal world + Bliss, flying
	 * 20 b/s: 10 / 19 -> 6 / 8 late frames per 30 s, render p99 16.7 -> 10.4 ms (2026-10-07; this morning it measured
	 * no better while Big Globe's thread pool starved everything)
	 */
	public volatile boolean sodiumFenceFix = true;
	/**
	 * the game's own fences (ring buffers for uniforms, fog, clouds, GUI, particles; fenced tasks) answered from the
	 * frame pacer when it already knows the frame is done (VanillaFenceMixin), instead of a driver round trip each
	 */
	public volatile boolean vanillaFenceFix = true;
	/**
	 * background worldgen pools (Minecraft's Worker-Main, Big Globe's) just below normal thread priority, file I/O at
	 * normal (ThreadPriorities): they inherited 5-10 from whichever thread started them and starved the GPU driver
	 */
	public volatile boolean threadPriorities = true;
	/**
	 * NVIDIA: GL calls run on the render thread instead of the driver's own thread (GL_DEBUG_OUTPUT_SYNCHRONOUS, what
	 * Sodium intends on this driver); see FramePacer.driverSubmission
	 */
	public volatile boolean nvidiaSyncSubmission = true;
	/**
	 * the client light engine publishes its light map as snapshots that share unchanged chunk columns
	 * (light/LayerSnapshot) instead of copying every section each frame light changes: 2-8 ms of the render thread per
	 * frame while Big Globe's tall chunks load. Same light, applied when the next world loads
	 */
	public volatile boolean lightSnapshots = true;
	/**
	 * milliseconds per frame the client spends handling queued packets (PacketBudgetMixin), the rest waits for the next
	 * frame in order; 0 = all at once (vanilla). A burst of Big Globe chunk packets took 10-30 ms of one frame
	 */
	public volatile float packetBudgetMs = 3f;
	/**
	 * R128: the packet budget of a frame that also runs a client tick (0: packetBudgetMs). Those frames ran late in
	 * flight - the tick's CPU comes before any GPU work - and the packets left over wait, in order, for the next frames.
	 * Off: flight A/B (0.75 vs 3 ms) showed no difference (gaps > 20 ms 44 vs 34)
	 */
	public volatile float tickPacketBudgetMs = 0f;
	/**
	 * shaderpack path: sections no real chunk overlaps are drawn once with depth writes (early depth testing works
	 * without the coverage mask's discard) instead of a depth pre-pass plus a colour pass - same picture, half the
	 * vertex work of the vertex-bound LOD pass. Only when the pack's own fragment stage does not discard
	 */
	public volatile boolean shaderSinglePass = true;
	/**
	 * shaderpack path: a depth-only pass of the LOD water before its colour pass, so the pack's (expensive) water
	 * shading runs only for the water surface in front, not for water hidden behind LOD terrain
	 */
	public volatile boolean shaderWaterPrepass = true;
	/** shaderpacks: the level cross-fade's dither moves every frame (packs with TAA blend it into a smooth fade) */
	public volatile boolean shaderFadeTemporal = true;
	/** the detail setting capped by the screen: LOD voxels stay >= ~1 px (smaller ones shimmered) */
	public volatile boolean capDetailByScreen = true;
	/** the player's chunk ticket follows it only while its area is half loaded (TicketPace: no backlog at 2000 b/s) */
	public volatile boolean ticketPace = true;
	/**
	 * milliseconds per frame for queued light tasks of received chunks (LightQueueBudgetMixin), growing with the
	 * backlog up to 2x; 0 = vanilla (at least 10 a frame, all of them past 1000)
	 */
	public volatile float lightTaskBudgetMs = 2f;
	/**
	 * milliseconds per frame (per light layer) for the client light engine's checks of changed blocks
	 * (LightCheckBudgetMixin): a big batch is done 64 at a time, each propagated fully, the rest next frame; grows with
	 * the backlog up to 2x. 0 = vanilla (everything in one frame)
	 */
	public volatile float lightCheckBudgetMs = 1.5f;
	/**
	 * milliseconds per frame shared by the deferred work above (packets, light tasks, light updates; FrameWork): in a
	 * flood of block changes they all ran at their maximum in the same frame. 0 = only their own budgets
	 */
	public volatile float frameWorkBudgetMs = 5f;
	/**
	 * the client light engine's per-frame update on its own thread in parallel with rendering (ClientLightWorker),
	 * with this budget per frame (ms; the rest next frame)
	 */
	public volatile boolean lightOffThread = true;
	public volatile float lightWorkerBudgetMs = 8f;
	/**
	 * at most this many Big Globe worldgen threads (BigGlobeThreadsMixin); -1 = a third of the CPU threads, 0 = Big
	 * Globe's own setting. Its default (all cores but 4) starved the render thread: the stutter when its chunks load
	 */
	public volatile int bigGlobeThreads = -1;
	/** Big Globe's own grass / leaf / water colours in the LODs (its colour scripts) instead of the biome's */
	public volatile boolean bigGlobeTints = true;
	/**
	 * Big Globe's trees made reproducible (BigGlobeTreeOrderMixin: the dungeon dispatcher no longer shifts the trees'
	 * random) and drawn exactly in the LODs from Big Globe's own tree script and seeds
	 */
	public volatile boolean bigGlobeExactTrees = true;
	/** Big Globe trees grown per world tick at most this long (BigGlobeForest pasting trees; its own way grew all ready ones at once) */
	public volatile float growthBudgetMs = 4f;
	/** colour entries snap each channel to cells this wide (8, 16, 32, 64): wider = fewer entries, bigger merged faces */
	public volatile int tintStep = 16;
	/** coarse Big Globe canopy dithered per column by crown cover (true) or solid where cover >= 0.5 (false) */
	public volatile boolean canopyDither = false;

	/**
	 * Big Globe's worker pool at most this big (its own setting: every core but 4). -1: the CPU budget's size - its tasks
	 * run inside the budget (CpuBudget.urgentTask), which keeps the render thread fed; a fixed 8 threads made real chunks
	 * fall far behind flight
	 */
	public int bigGlobeThreadCap() {
		int v = bigGlobeThreads;
		return v < 0 ? CpuBudget.PERMITS : v;
	}
	/**
	 * player chunk loads in flight at once (vanilla 4); 0 = no limit. Measured flying 40 b/s with parallel steps: 4 left
	 * the fewest missing chunks near the player (16 of 49 within 4 chunks; 32: 25, no limit: 37 - a whole view in
	 * generation at once, none of it finished in time). Read when a world opens
	 */
	public volatile int chunkLoadingThrottle = 4;
	/**
	 * CpuBudget: LOD threads while the camera moves or the player's chunks are behind (-1 = the whole budget, the
	 * game's own work still going first), and what the LODs keep while the game's work waits (-1 = half the budget)
	 */
	public volatile int lodMovingThreads = -1;
	public volatile int lodReserveThreads = -1;
	/**
	 * LOD work within this many blocks of the camera keeps the reserve against real chunks (LodManager.nearestBlocks).
	 * Flying 40 b/s: 4096 -> real chunks ~28.6/s, ~18 of 49 missing near the player; 1536 -> ~30/s, ~14; the LODs to 8 km
	 * at their final detail the same (99%)
	 */
	public volatile int lodNearBlocks = 1536;
	/** threads computing Big Globe's forest (the game's trees, the LODs' exact trees); -1 = auto. Read at start */
	public volatile int forestThreads = -1;
	/** real chunks (Big Globe's worker pool) generated in the order the player needs them (GenOrder) */
	public volatile boolean genOrder = true;
	/**
	 * the generation steps vanilla runs on one serial executor (structures, surface, features...) in parallel with
	 * per-chunk locks (ParallelSteps); read per step
	 */
	public volatile boolean parallelSteps = true;
	/**
	 * R152: a chunk's features wait for those of its neighbours nearer the player that are on their way
	 * (ParallelSteps): the server decorates in the order the LOD trees assume (GenOrder's), not in whatever order the
	 * chunk locks let through - a tree's neighbours' trees and the ground they change (snowy spruces turn it to snow
	 * block) decide where it can stand. Replaying the server's own order: lavender forest trunks at the same column 51 ->
	 * 99%. Read per step
	 */
	public volatile boolean orderedFeatures = true;
	/** LODs cast shadows in shaderpacks with a dh_shadow program, where no real chunk is (IrisDhPath.renderShadow) */
	public volatile boolean lodShadows = true;
	/**
	 * shaderpacks without a LOD shadow program (R122): their LOD programs take the pack's own "past the shadow
	 * distance" lighting everywhere - sky light instead of a shadow map the LODs are not in
	 */
	public volatile boolean lodShadowFallback = true;
	/** shaderpacks: sections the shadow map needs are meshed although the camera never saw them (SodiumShadowBuildMixin) */
	public volatile boolean shadowBuilds = true;
	/** finer LOD levels replacing coarser ones on screen cross-fade (ordered dither, 0.6 s) instead of popping in */
	public volatile boolean lodFade = true;
	/** Big Globe surface nodes hold only the band of heights around their terrain (NodeVolume.band) */
	public volatile boolean lodBand = true;
	/** LODs come in waves: the whole view coarse first, then finer waves outwards from the camera (LodManager) */
	public volatile boolean lodWaves = true;
	/**
	 * the draw set is worked out again only under the root nodes whose nodes changed (LodManager.computeDrawSet); off:
	 * the whole tree each time. debugDrawCheck: each incremental draw set is checked against a whole one (harness)
	 */
	public volatile boolean incrementalDraw = true;
	/** P3: the incremental draw set also keeps whole blocks (2048 blocks wide: their cells and the nodes above them) */
	public volatile boolean drawBlocks = true;
	/** GreedyMesher: only the voxels next to another class are looked at (bit rows), off = every voxel (harness meshcheck) */
	public volatile boolean fastMesh = true;
	/** band builds give Big Globe's columns the band's height range too (its per-column work spans that range) */
	public volatile boolean lodBandParams = true;
	/** nodes (levels 0-2) whose every column is a real chunk's: built from them alone, nothing generated */
	public volatile boolean lodRealOnly = true;
	/** harness: every cached Big Globe structure lookup (BigGlobeExactTrees) is done again and compared */
	public volatile boolean debugStructureCacheCheck = false;
	/** the forest pool's queue is sorted again by the player's position once it moved 256+ blocks */
	public volatile boolean forestResort = true;
	/** flying: Big Globe structure lookups (lakes) still for the regions around the player (BigGlobeSource) */
	public volatile boolean nearLakesFlying = true;
	public volatile boolean debugDrawCheck = false;
	public volatile int pregenRadiusChunks = 32;
	/** chunks the server generates for the band at once: standing still / moving (half of it flying fast) */
	public volatile int pregenStill = 8;
	public volatile int pregenMoving = 4;
	/**
	 * chunks the server generates for the band at once while the LODs of the view are still loading (a backlog of
	 * nodes): the predicted LODs first, the real chunks under them after. Both at once put more busy threads on the
	 * CPU than it has cores (see CpuBudget.external): stutter, and neither was faster for it
	 */
	public volatile int pregenLoading = 1;
	/** the LOD threads' share shrinks by the game's own busy world generation threads (CpuBudget.external) */
	public volatile boolean cpuAdaptive = true;
	/** the LOD threads' share shrinks while a stalling collector (ZGC) runs short of heap (GcGovernor) */
	public volatile boolean gcGovernor = true;
	/** a chunk's noise chunk is let go once its carvers are done (NoiseChunkReleaseMixin, ExactGenerator) */
	public volatile boolean releaseNoiseChunks = true;
	/** standing still, exact generation leaves the band's area to the band (the real chunks themselves) */
	public volatile boolean exactSkipBand = true;
	/** the band's finished chunks stay ticketed for half a minute (PregenBand.held): their neighbourhood is saved once */
	public volatile boolean pregenHoldTickets = true;
	/** the fps cap (video settings) kept on an exact time grid instead of vanilla's sleep, which wakes up late */
	public volatile boolean preciseFrameLimiter = true;
	/** R137: the mod's fixes for shaderpacks (Bliss) applied as Iris reads a pack (compat.iris.ShaderPackFixes) */
	public volatile boolean shaderPackFixes = true;
	/** R135: the LOD distance at most as far as the camera's height lets anything be seen (LodManager.visibleChunks) */
	public volatile boolean heightLimitedDistance = true;
	/** R135: no LODs wholly outside the world border (nothing exists there) */
	public volatile boolean clipAtWorldBorder = true;
	/** R134: menus outside a world run at the video settings' fps limit (vanilla: 60 there) */
	public volatile boolean menusAtFpsLimit = true;
	/**
	 * finished LOD meshes are saved with the world (singleplayer: in the world folder, multiplayer: in the game
	 * folder per server) and shown straight from disk next time instead of being generated again
	 */
	public volatile boolean saveLods = true;
	/** a column drawn this long counts as built even if a surface section never is (enclosed underground ones) */
	public volatile int coverageFallbackMs = 1500;
	/** debug: never hide LODs under real chunks */
	public volatile boolean debugNoCoverage = false;
	/** harness A/B: covered water columns hide the LOD floor under the water too (no 253 keep) */
	public volatile boolean debugNoUnderwaterKeep = false;
	/**
	 * exact generation also runs around the world's surface structures (villages, temples, outposts, ...) within this
	 * many chunks, while the player stands still, so they show in the LODs with the real terrain (0 = off)
	 */
	public volatile int structureRadiusChunks = 192;
	/**
	 * structures as part of the LOD nodes (gen.structure.StructureLayer, R86): made with the node that shows their
	 * ground, at every level up to structureMaxLevel, any distance. Off: the old stamps (structureRadiusChunks)
	 */
	public volatile boolean structureLayer = true;
	public volatile int structureMaxLevel = 5;
	/** threads for exact generation (low priority) */
	public volatile int exactThreads = Math.max(2, Runtime.getRuntime().availableProcessors() / 3);
	/** convert chunks the client receives into LOD data (real terrain overrides seed terrain) */
	public volatile boolean ingestChunks = true;
	/** approximate trees in seed-generated terrain */
	public volatile boolean trees = true;
	/**
	 * R125: near the player (out to exactTreeChunks) the predicted trees are the world's own - its tree features placed
	 * with its own per-chunk seeds over the predicted ground (gen.structure.TreeLayer) - instead of the hashed scatter:
	 * the trees stand where the real chunks will have them, so they no longer jump when the chunks load in flight
	 */
	public volatile boolean exactTrees = true;
	/** how far the world's own trees reach (chunks, roughly: the edge is the finest LOD ring's, made ragged) */
	public volatile int exactTreeChunks = 256;
	/**
	 * R125: the edge between the finest ring with the world's own trees and the next one is ragged - nodes of the coarser
	 * level reach into the finer square at random, deeper the fewer - not a straight square line where trees and voxel
	 * size change
	 */
	public volatile boolean raggedRings = true;
	/**
	 * Big Globe: its caves carved into the LODs (its own cave scripts, as its chunks have them) up to this level, once
	 * the camera went deep underground; -1 = never (underground filled, as Big Globe's own LODs do). Seen from inside a
	 * cave only (cave meshes).
	 */
	public volatile int bigGlobeCaveLevels = 3;
	/**
	 * a coarse level built under the finer rings too (-1 = none): it stands in where finer nodes are not ready yet
	 * (after a teleport, flying fast) - holes before. Level 3 = 8-block voxels, ~256 nodes more, cheap
	 */
	public volatile int fallbackLevel = 3;
	/** Big Globe: its structures' terrain changes in the LODs (lakes, the ground under villages and houses) */
	public volatile boolean bigGlobeStructureTerrain = true;
	/** Big Globe's nether: its rock replacers (bedrock, the rock layer bands) on the LOD columns, as its generator runs them */
	public volatile boolean bigGlobeRockLayers = true;
	/** Big Globe's nether: its decoration (fungi, vines, glowstone, magma, fire, spires...) exactly in the level-0 LODs */
	public volatile boolean bigGlobeNetherDecoration = true;
	/**
	 * Big Globe's nether on the coarse levels: the lava sea's magma crust and the obsidian spires exactly (levels 1-5),
	 * its trees and glowstone grown by its own features at modelled spots (levels 1-3) - NetherModel
	 */
	public volatile boolean bigGlobeNetherFarDecoration = true;
	/** Big Globe's nether, level 1: every voxel from all its block columns of the raw chunks (exact) instead of one sample */
	public volatile boolean bigGlobeNetherExactL1 = true;
	/** ... built from sample columns first (quick), exactly after every node not shown yet */
	public volatile boolean bigGlobeLazyExactL1 = true;
	/** Big Globe's nether, level 0 past this many blocks from the player: exact terrain first, the decoration after every node not shown yet */
	public volatile boolean bigGlobeLazyDecorL0 = true;
	public volatile int bigGlobeLazyDecorL0Blocks = 256;
	/**
	 * Big Globe, levels 0-2: its forest exactly (BigGlobeRegionGrowth) and the plants within this many blocks of the
	 * player, the tree model (no plants) farther out (R85: the exact forest of the whole level-0..2 range was a backlog
	 * of ~10k regions never caught up with, every such node was built twice, and the trees swapped when it came; 768: a
	 * block is ~1 px there at 1440p, FOV 90). -1: everywhere
	 */
	public volatile int bigGlobeExactForestBlocks = 768;
	/** Big Globe under a roof: only its raw overriders' direct column values computed before they run (BigGlobeSource.rawDeps) */
	public volatile boolean bigGlobeDirectDeps = true;
	/** predicted LODs under a roof (the nether) lit by what glows in them (lava, glowstone...), as the real chunks are */
	public volatile boolean lodBlockLight = true;
	/** ambient occlusion on the LODs' blocks, like vanilla's smooth lighting (level 0: seen zoomed in, and next to the real chunks) */
	public volatile boolean lodAo = true;
	/**
	 * Big Globe: a tree's blocks go into the loaded chunks it reaches while its marker waits for the rest of its area
	 * (BigGlobeForest.early): no treeless band of real chunks at the render distance, no trees popping in
	 */
	public volatile boolean bigGlobeEarlyTrees = true;
	/**
	 * deep underground: a wall of dark rock far behind everything (LodManager.updateBackstop) - where neither real
	 * chunks nor LODs have anything (a gap in a coarse cave, a cave past the carved levels) a shaderpack drew its sky
	 */
	public volatile boolean caveBackstop = true;
	/** grass, flowers, vines, lily pads... drawn in the nearest LOD level (their own draw) */
	public volatile boolean plants = true;
	/** block textures on LOD faces (average colour beyond ~1 px per block either way) */
	public volatile boolean textures = true;
	/** push vanilla fog out to the LOD distance and fog LODs the same way */
	public volatile boolean fog = true;
	/**
	 * underground (no sky light at the eye) the fog comes back to the real chunks and turns dark: LODs only hold the
	 * surface, so past the real chunks a cave would otherwise open onto the sky and the terrain seen from below
	 */
	public volatile boolean caveDarkness = false;
	/** where the LOD fog starts, as a fraction of the LOD distance */
	public volatile float fogStart = 0.55f;
	/**
	 * upload budget per frame, in KiB. 1 MiB: interleaved A/B in a Big Globe world with Bliss, flying 20 b/s: 16 late
	 * frames at 4 MiB vs 1 at 1 MiB (each section is its own GPU copy; hundreds a frame stalled the driver). Upload speed
	 * never limits how fast LODs appear (generation does): 60 MiB/s at a 60 fps cap
	 */
	public volatile int uploadKiBPerFrame = 1024;
	/**
	 * LOD geometry uploads copied into place by one compute dispatch per frame instead of one buffer copy per section
	 * (GeometryArena.flushScatter)
	 */
	public volatile boolean batchedUploads = true;
	/**
	 * hand-over: when a real chunk appears over its LOD, the LOD version fades out over it in this many ms instead of
	 * vanishing at once (0 = off)
	 */
	public volatile int handoverFadeMs = 750;
	/** disable vanilla/Sodium chunk fade-in while LODs are shown (it fades from fog colour over the LODs) */
	public volatile boolean disableChunkFade = true;
	/** with an Iris shaderpack that has Distant Horizons programs, render LODs through them (pack lighting/fog) */
	public volatile boolean shaderIntegration = true;
	/**
	 * shaderpack integration: a depth-only pass first, so the pack's (expensive) lighting runs once per visible LOD
	 * pixel instead of once per overlapping LOD surface
	 */
	public volatile boolean shaderDepthPrepass = true;
	/**
	 * with a shaderpack: LODs are hidden under real chunks only within this fraction of the render distance (packs fade
	 * real terrain out towards its edge and expect LODs behind it there)
	 */
	public volatile float shaderCoverage = 0.4f;
	/** skip LOD sections hidden behind nearer terrain (last frame's depth pyramid) */
	public volatile boolean occlusionCulling = true;
	/**
	 * R128: after the section cull, every quad on its own (qcull.comp) - frustum, facing, hidden behind last frame's
	 * nearest opaque surfaces - and only the rest is drawn. Seen from the ground most far quads lie behind nearer land
	 */
	public volatile boolean quadCulling = true;
	/**
	 * R128: glFlush at points of the frame (bits: 1 the level's start, 2 after the shadow pass, 4 after the opaque
	 * terrain, 8 after the LOD opaque draw, 16 the frame's start, 32 every GpuMarks point - about 25 a frame, from the
	 * client tick to the GUI). With synchronous submission (nvidiaSyncSubmission) the driver holds commands back while
	 * the render thread works on and the GPU waits idle for them: in a frame with a client tick (3-4 ms of CPU first)
	 * the GPU started late and the frame missed its slot. Bliss flight at the 60 cap, interleaved A/B: display gaps
	 * > 18 ms 157 -> 71, > 20 ms 33 -> 19 (32); one point alone did little
	 */
	public volatile int flushPoints = 32;
	/**
	 * flushPoints: at most one glFlush within this many microseconds (0: at every point). 300: Bliss flight paced as
	 * with every point (gaps > 18 ms 18 vs 21), no pack uncapped 377 fps vs 369 every point (379 without flushes)
	 */
	public volatile int flushGapUs = 300;
	/**
	 * R128: the draw set (which LOD nodes are drawn, LodManager.computeDrawSet: 1-5 ms on the render thread while
	 * flying) is worked out at the end of a frame, after the shaderpack's composite passes were sent - the GPU is busy
	 * with them for several ms and the render thread would only wait for the frame's slot - and used from the next
	 * frame on, instead of in the middle of the frame with the GPU waiting for the LOD draw. A change shows one frame
	 * later (finished fade-outs stay faded out until then)
	 */
	public volatile boolean deferDrawSet = true;
	/**
	 * R128 (with deferDrawSet): the finished LOD meshes are uploaded at the frame's end too (their staging copies, GPU
	 * copies and section records sent there), not in the middle of the frame (up to 1.5 ms there while flying).
	 * Off: interleaved flight A/B showed no difference in pacing (gaps > 18 ms 34 vs 29, > 20 ms 8 vs 11)
	 */
	public volatile boolean deferUploads = false;
	/**
	 * R152: new meshes change the draw set at most this often (ms; camera moves and fades at once). Each draw set costs
	 * the render thread ~1.3 ms while flying (re-covering the root around the player); 25 ms was ~38 of them a second.
	 * 50: flight 1% low 88 -> 95.5 fps, average 333 -> 352 (5 interleaved pairs, every pair better); 100 no better
	 */
	public volatile int drawSetUploadMs = 50;
	/**
	 * R128: the render thread's Java priority (0: left as it is, 5 normal, 7 above normal on Windows, 10 highest). At
	 * normal it shared cores with the integrated server, Sodium's builders and the game's other normal threads while
	 * flying over new land: now and then preempted for a few ms - the longest frames. Bliss flight at the 60 cap,
	 * interleaved A/B, normal vs 7: display gaps > 18 ms 182 -> 108, > 20 ms 57 -> 32, > 25 ms 10 -> 1, max 43 -> 28 ms
	 */
	public volatile int renderPriority = 7;
	/**
	 * zooming (zoom mods, spyglass, narrow field of view) refines LODs inside the zoomed view to about the same
	 * on-screen voxel size as unzoomed, and runs exact generation where the view is aimed
	 */
	public volatile boolean zoomDetail = true;
	/**
	 * D: unzoomed, the nodes in view whose voxels stand out on screen anyway (mountains, cliffs - the box of their
	 * heights is tall on screen) are split into finer ones, within a node budget, built after the rings: more detail
	 * where blocky terrain shows, none spent on flat ground or behind the camera
	 */
	public volatile boolean adaptiveDetail = true;
	/** debug (harness): compare every re-ingested chunk with its stored version (generation determinism checks) */
	public volatile boolean debugCompareIngest = false;
	/** debug: colour LOD faces by level */
	public volatile boolean debugLevels = false;
	/** debug: freeze LOD culling/selection at the current camera */
	public volatile boolean debugFreeze = false;

	private final Map<String, Consumer<String>> setters = new LinkedHashMap<>();
	private final Map<String, java.util.function.Supplier<String>> getters = new LinkedHashMap<>();
	private final java.util.List<Runnable> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

	private EhConfig() {
		bool("enabled", v -> enabled = v, () -> enabled);
		integer("lodDistanceChunks", v -> lodDistanceChunks = clamp(v, 32, MAX_LOD_CHUNKS), () -> lodDistanceChunks);
		integer("lodDistanceRoofChunks", v -> lodDistanceRoofChunks = clamp(v, 32, 65536), () -> lodDistanceRoofChunks);
		integer("quality", v -> quality = clamp(v & ~1, 8, MAX_QUALITY), () -> quality);
		integer("threads", v -> threads = clamp(v, 1, 64), () -> threads);
		integer("compute", v -> {
			compute = clamp(v, 0, 100);
			CpuBudget.reconfigure();
		}, () -> compute);
		bool("seedGeneration", v -> seedGeneration = v, () -> seedGeneration);
		bool("exactGeneration", v -> exactGeneration = v, () -> exactGeneration);
		integer("exactRadiusChunks", v -> exactRadiusChunks = clamp(v, 0, 1024), () -> exactRadiusChunks);
		integer("exactThreads", v -> exactThreads = clamp(v, 1, 32), () -> exactThreads);
		integer("cpuThreads", v -> cpuThreads = clamp(v, 0, 256), () -> cpuThreads);
		integer("framePacing", v -> framePacing = clamp(v, 0, 3), () -> framePacing);
		bool("gpuPacedClock", v -> gpuPacedClock = v, () -> gpuPacedClock);
		bool("parallelChunkCompression", v -> parallelChunkCompression = v, () -> parallelChunkCompression);
		bool("debugChunkPackCheck", v -> debugChunkPackCheck = v, () -> debugChunkPackCheck);
		bool("pregen", v -> pregen = v, () -> pregen);
		integer("pregenRadiusChunks", v -> pregenRadiusChunks = clamp(v, 0, 256), () -> pregenRadiusChunks);
		bool("pregenBigGlobe", v -> pregenBigGlobe = v, () -> pregenBigGlobe);
		bool("sodiumFenceFix", v -> sodiumFenceFix = v, () -> sodiumFenceFix);
		bool("vanillaFenceFix", v -> vanillaFenceFix = v, () -> vanillaFenceFix);
		bool("threadPriorities", v -> threadPriorities = v, () -> threadPriorities);
		bool("nvidiaSyncSubmission", v -> nvidiaSyncSubmission = v, () -> nvidiaSyncSubmission);
		bool("lightSnapshots", v -> lightSnapshots = v, () -> lightSnapshots);
		setters.put("frameWorkBudgetMs", v -> frameWorkBudgetMs = Math.max(0f, Math.min(50f, Float.parseFloat(v))));
		getters.put("frameWorkBudgetMs", () -> Float.toString(frameWorkBudgetMs));
		bool("lightOffThread", v -> lightOffThread = v, () -> lightOffThread);
		setters.put("lightWorkerBudgetMs", v -> lightWorkerBudgetMs = Math.max(1f, Math.min(50f, Float.parseFloat(v))));
		getters.put("lightWorkerBudgetMs", () -> Float.toString(lightWorkerBudgetMs));
		bool("shaderSinglePass", v -> shaderSinglePass = v, () -> shaderSinglePass);
		bool("batchedUploads", v -> batchedUploads = v, () -> batchedUploads);
		bool("shaderWaterPrepass", v -> shaderWaterPrepass = v, () -> shaderWaterPrepass);
		bool("shaderFadeTemporal", v -> shaderFadeTemporal = v, () -> shaderFadeTemporal);
		bool("capDetailByScreen", v -> capDetailByScreen = v, () -> capDetailByScreen);
		bool("ticketPace", v -> ticketPace = v, () -> ticketPace);
		setters.put("packetBudgetMs", v -> packetBudgetMs = Math.max(0f, Math.min(50f, Float.parseFloat(v))));
		getters.put("packetBudgetMs", () -> Float.toString(packetBudgetMs));
		setters.put("tickPacketBudgetMs", v -> tickPacketBudgetMs = Math.max(0f, Math.min(50f, Float.parseFloat(v))));
		getters.put("tickPacketBudgetMs", () -> Float.toString(tickPacketBudgetMs));
		setters.put("lightTaskBudgetMs", v -> lightTaskBudgetMs = Math.max(0f, Math.min(50f, Float.parseFloat(v))));
		getters.put("lightTaskBudgetMs", () -> Float.toString(lightTaskBudgetMs));
		setters.put("lightCheckBudgetMs", v -> lightCheckBudgetMs = Math.max(0f, Math.min(50f, Float.parseFloat(v))));
		getters.put("lightCheckBudgetMs", () -> Float.toString(lightCheckBudgetMs));
		integer("bigGlobeThreads", v -> bigGlobeThreads = clamp(v, -1, 256), () -> bigGlobeThreads);
		integer("chunkLoadingThrottle", v -> chunkLoadingThrottle = clamp(v, 0, 1 << 20), () -> chunkLoadingThrottle);
		integer("lodMovingThreads", v -> lodMovingThreads = clamp(v, -1, 256), () -> lodMovingThreads);
		integer("lodReserveThreads", v -> lodReserveThreads = clamp(v, -1, 256), () -> lodReserveThreads);
		integer("lodNearBlocks", v -> lodNearBlocks = clamp(v, 0, 1 << 20), () -> lodNearBlocks);
		integer("forestThreads", v -> forestThreads = clamp(v, -1, 64), () -> forestThreads);
		bool("genOrder", v -> genOrder = v, () -> genOrder);
		bool("parallelSteps", v -> parallelSteps = v, () -> parallelSteps);
		bool("orderedFeatures", v -> orderedFeatures = v, () -> orderedFeatures);
		bool("lodShadows", v -> lodShadows = v, () -> lodShadows);
		bool("lodShadowFallback", v -> lodShadowFallback = v, () -> lodShadowFallback);
		bool("shadowBuilds", v -> shadowBuilds = v, () -> shadowBuilds);
		bool("lodFade", v -> lodFade = v, () -> lodFade);
		bool("lodBand", v -> lodBand = v, () -> lodBand);
		bool("lodWaves", v -> lodWaves = v, () -> lodWaves);
		bool("incrementalDraw", v -> incrementalDraw = v, () -> incrementalDraw);
		bool("drawBlocks", v -> drawBlocks = v, () -> drawBlocks);
		bool("fastMesh", v -> fastMesh = v, () -> fastMesh);
		bool("lodBandParams", v -> lodBandParams = v, () -> lodBandParams);
		bool("lodRealOnly", v -> lodRealOnly = v, () -> lodRealOnly);
		bool("debugStructureCacheCheck", v -> debugStructureCacheCheck = v, () -> debugStructureCacheCheck);
		bool("forestResort", v -> forestResort = v, () -> forestResort);
		bool("nearLakesFlying", v -> nearLakesFlying = v, () -> nearLakesFlying);
		bool("debugDrawCheck", v -> debugDrawCheck = v, () -> debugDrawCheck);
		bool("bigGlobeTints", v -> bigGlobeTints = v, () -> bigGlobeTints);
		bool("bigGlobeExactTrees", v -> bigGlobeExactTrees = v, () -> bigGlobeExactTrees);
		setters.put("growthBudgetMs", v -> growthBudgetMs = Math.max(0.5f, Math.min(50f, Float.parseFloat(v))));
		getters.put("growthBudgetMs", () -> Float.toString(growthBudgetMs));
		integer("tintStep", v -> tintStep = Integer.highestOneBit(clamp(v, 8, 64)), () -> tintStep);
		bool("canopyDither", v -> canopyDither = v, () -> canopyDither);
		integer("pregenStill", v -> pregenStill = clamp(v, 0, 64), () -> pregenStill);
		integer("pregenMoving", v -> pregenMoving = clamp(v, 0, 64), () -> pregenMoving);
		integer("pregenLoading", v -> pregenLoading = clamp(v, 0, 64), () -> pregenLoading);
		bool("cpuAdaptive", v -> cpuAdaptive = v, () -> cpuAdaptive);
		bool("gcGovernor", v -> gcGovernor = v, () -> gcGovernor);
		bool("releaseNoiseChunks", v -> releaseNoiseChunks = v, () -> releaseNoiseChunks);
		bool("pregenHoldTickets", v -> pregenHoldTickets = v, () -> pregenHoldTickets);
		bool("exactSkipBand", v -> exactSkipBand = v, () -> exactSkipBand);
		bool("fastVanillaNoise", v -> dev.extremehorizons.gen.FastNoise.vanillaOn = v, () -> dev.extremehorizons.gen.FastNoise.vanillaOn);
		bool("overlayCoarseColumns", v -> dev.extremehorizons.ingest.RealOverlay.coarseColumns = v, () -> dev.extremehorizons.ingest.RealOverlay.coarseColumns);
		bool("overlaySkyRows", v -> dev.extremehorizons.ingest.RealOverlay.skyRows = v, () -> dev.extremehorizons.ingest.RealOverlay.skyRows);
		bool("fastVanillaColumns", v -> dev.extremehorizons.gen.NoiseColumns.on = v, () -> dev.extremehorizons.gen.NoiseColumns.on);
		bool("exactBiomeCache", v -> dev.extremehorizons.gen.exact.LodGenRegion.cacheOutsideBiomes = v, () -> dev.extremehorizons.gen.exact.LodGenRegion.cacheOutsideBiomes);
		bool("preciseFrameLimiter", v -> preciseFrameLimiter = v, () -> preciseFrameLimiter);
		bool("shaderPackFixes", v -> {
			shaderPackFixes = v;
			dev.extremehorizons.compat.iris.ShaderPackFixes.enabled = v;
		}, () -> shaderPackFixes);
		bool("menusAtFpsLimit", v -> menusAtFpsLimit = v, () -> menusAtFpsLimit);
		bool("clipAtWorldBorder", v -> clipAtWorldBorder = v, () -> clipAtWorldBorder);
		bool("heightLimitedDistance", v -> heightLimitedDistance = v, () -> heightLimitedDistance);
		bool("saveLods", v -> saveLods = v, () -> saveLods);
		integer("coverageFallbackMs", v -> coverageFallbackMs = clamp(v, 0, 1_000_000), () -> coverageFallbackMs);
		bool("debugNoCoverage", v -> debugNoCoverage = v, () -> debugNoCoverage);
		bool("debugNoUnderwaterKeep", v -> debugNoUnderwaterKeep = v, () -> debugNoUnderwaterKeep);
		integer("structureRadiusChunks", v -> structureRadiusChunks = clamp(v, 0, 2048), () -> structureRadiusChunks);
		bool("structureLayer", v -> structureLayer = v, () -> structureLayer);
		integer("structureMaxLevel", v -> structureMaxLevel = clamp(v, -1, 5), () -> structureMaxLevel);
		bool("ingestChunks", v -> ingestChunks = v, () -> ingestChunks);
		bool("trees", v -> trees = v, () -> trees);
		bool("exactTrees", v -> exactTrees = v, () -> exactTrees);
		integer("exactTreeChunks", v -> exactTreeChunks = clamp(v, 8, 256), () -> exactTreeChunks);
		bool("raggedRings", v -> raggedRings = v, () -> raggedRings);
		bool("plants", v -> plants = v, () -> plants);
		integer("bigGlobeCaveLevels", v -> bigGlobeCaveLevels = clamp(v, -1, 11), () -> bigGlobeCaveLevels);
		bool("bigGlobeStructureTerrain", v -> bigGlobeStructureTerrain = v, () -> bigGlobeStructureTerrain);
		bool("bigGlobeRockLayers", v -> bigGlobeRockLayers = v, () -> bigGlobeRockLayers);
		bool("bigGlobeNetherDecoration", v -> bigGlobeNetherDecoration = v, () -> bigGlobeNetherDecoration);
		bool("bigGlobeNetherFarDecoration", v -> bigGlobeNetherFarDecoration = v, () -> bigGlobeNetherFarDecoration);
		bool("bigGlobeNetherExactL1", v -> bigGlobeNetherExactL1 = v, () -> bigGlobeNetherExactL1);
		bool("bigGlobeLazyExactL1", v -> bigGlobeLazyExactL1 = v, () -> bigGlobeLazyExactL1);
		bool("bigGlobeLazyDecorL0", v -> bigGlobeLazyDecorL0 = v, () -> bigGlobeLazyDecorL0);
		integer("bigGlobeLazyDecorL0Blocks", v -> bigGlobeLazyDecorL0Blocks = Math.max(0, v), () -> bigGlobeLazyDecorL0Blocks);
		integer("bigGlobeExactForestBlocks", v -> bigGlobeExactForestBlocks = Math.max(-1, v), () -> bigGlobeExactForestBlocks);
		bool("bigGlobeDirectDeps", v -> bigGlobeDirectDeps = v, () -> bigGlobeDirectDeps);
		bool("lodBlockLight", v -> lodBlockLight = v, () -> lodBlockLight);
		bool("lodAo", v -> lodAo = v, () -> lodAo);
		bool("bigGlobeEarlyTrees", v -> bigGlobeEarlyTrees = v, () -> bigGlobeEarlyTrees);
		bool("caveBackstop", v -> caveBackstop = v, () -> caveBackstop);
		integer("fallbackLevel", v -> fallbackLevel = clamp(v, -1, 11), () -> fallbackLevel);
		bool("textures", v -> textures = v, () -> textures);
		bool("fog", v -> fog = v, () -> fog);
		bool("caveDarkness", v -> caveDarkness = v, () -> caveDarkness);
		setters.put("fogStart", s -> fogStart = Math.max(0f, Math.min(0.99f, Float.parseFloat(s))));
		getters.put("fogStart", () -> Float.toString(fogStart));
		integer("uploadKiBPerFrame", v -> uploadKiBPerFrame = clamp(v, 256, 262144), () -> uploadKiBPerFrame);
		bool("disableChunkFade", v -> disableChunkFade = v, () -> disableChunkFade);
		integer("handoverFadeMs", v -> handoverFadeMs = clamp(v, 0, 5000), () -> handoverFadeMs);
		bool("shaderIntegration", v -> shaderIntegration = v, () -> shaderIntegration);
		bool("shaderDepthPrepass", v -> shaderDepthPrepass = v, () -> shaderDepthPrepass);
		setters.put("shaderCoverage", v -> shaderCoverage = Math.max(0f, Math.min(1f, Float.parseFloat(v))));
		getters.put("shaderCoverage", () -> Float.toString(shaderCoverage));
		bool("occlusionCulling", v -> occlusionCulling = v, () -> occlusionCulling);
		bool("zoomDetail", v -> zoomDetail = v, () -> zoomDetail);
		bool("adaptiveDetail", v -> adaptiveDetail = v, () -> adaptiveDetail);
		bool("quadCulling", v -> quadCulling = v, () -> quadCulling);
		bool("deferDrawSet", v -> deferDrawSet = v, () -> deferDrawSet);
		bool("deferUploads", v -> deferUploads = v, () -> deferUploads);
		setters.put("drawSetUploadMs", v -> drawSetUploadMs = Math.max(0, Math.min(1000, Integer.parseInt(v.trim()))));
		getters.put("drawSetUploadMs", () -> Integer.toString(drawSetUploadMs));
		setters.put("renderPriority", v -> renderPriority = Math.max(0, Math.min(10, Integer.parseInt(v.trim()))));
		getters.put("renderPriority", () -> Integer.toString(renderPriority));
		setters.put("flushPoints", v -> flushPoints = Integer.parseInt(v.trim()));
		setters.put("flushGapUs", v -> flushGapUs = Math.max(0, Integer.parseInt(v.trim())));
		getters.put("flushGapUs", () -> Integer.toString(flushGapUs));
		getters.put("flushPoints", () -> Integer.toString(flushPoints));
		bool("debugLevels", v -> debugLevels = v, () -> debugLevels);
		bool("debugCompareIngest", v -> debugCompareIngest = v, () -> debugCompareIngest);
		bool("debugFreeze", v -> debugFreeze = v, () -> debugFreeze);
	}

	/** the LOD distance (chunks) for the dimension the client is in: lodDistanceRoofChunks where it has a roof */
	public int distanceChunks() {
		var lvl = net.minecraft.client.Minecraft.getInstance().level;
		return lvl != null && lvl.dimensionType().hasCeiling() ? Math.min(lodDistanceChunks, lodDistanceRoofChunks) : lodDistanceChunks;
	}

	public static EhConfig get() {
		return INSTANCE;
	}

	private static int clamp(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	private void bool(String key, Consumer<Boolean> set, java.util.function.Supplier<Boolean> get) {
		setters.put(key, s -> set.accept(Boolean.parseBoolean(s.trim())));
		getters.put(key, () -> Boolean.toString(get.get()));
	}

	private void integer(String key, Consumer<Integer> set, java.util.function.Supplier<Integer> get) {
		setters.put(key, s -> set.accept(Integer.parseInt(s.trim())));
		getters.put(key, () -> Integer.toString(get.get()));
	}

	public java.util.Set<String> keys() {
		return setters.keySet();
	}

	public String getString(String key) {
		var g = getters.get(key);
		return g == null ? null : g.get();
	}

	public boolean set(String key, String value) {
		Consumer<String> s = setters.get(key);
		if (s == null) {
			ExtremeHorizons.LOG.warn("unknown config key {}", key);
			return false;
		}
		try {
			s.accept(value);
		} catch (RuntimeException e) {
			ExtremeHorizons.LOG.warn("bad value {} for {}", value, key);
			return false;
		}
		for (Runnable r : listeners) {
			r.run();
		}
		return true;
	}

	public void onChange(Runnable r) {
		listeners.add(r);
	}

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("extremehorizons.properties");
	}

	/**
	 * the settings file's format version. Every key is written out, so an old file holds the defaults of its day as if
	 * they were choices: keys whose default changed because of measurements are moved to the new default once
	 */
	private static final int CONFIG_VERSION = 4;

	public void load() {
		Path f = file();
		if (Files.isRegularFile(f)) {
			Properties p = new Properties();
			try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
				p.load(r);
				for (String k : p.stringPropertyNames()) {
					Consumer<String> s = setters.get(k);
					if (s != null) {
						try {
							s.accept(p.getProperty(k));
						} catch (RuntimeException e) {
							ExtremeHorizons.LOG.warn("bad config value {}={}", k, p.getProperty(k));
						}
					}
				}
				int version = 1;
				try {
					version = Integer.parseInt(p.getProperty("configVersion", "1").trim());
				} catch (NumberFormatException ignored) {
				}
				if (version < 2) {
					// 2026-10-07 (stutter work): Sodium's fence checks from the frame pacer (was off), 1 MiB uploads a
					// frame (4 MiB made Big Globe worlds stutter)
					sodiumFenceFix = true;
					if (uploadKiBPerFrame == 4096) {
						uploadKiBPerFrame = 1024;
					}
					ExtremeHorizons.LOG.info("settings file from an older version: sodiumFenceFix and uploadKiBPerFrame moved to the new defaults");
				}
				if (version < 3 && bigGlobeCaveLevels < 3) {
					// 2026-10-14 (R53, caves): carved caves out to level 3 (~4000 blocks) - files had -1 (never) or 1 from
					// older defaults, and deep underground everything past the carved levels was a hole (Bliss: its sky)
					bigGlobeCaveLevels = 3;
					ExtremeHorizons.LOG.info("settings file from an older version: bigGlobeCaveLevels moved to the new default (3)");
				}
				if (version < 4 && exactTreeChunks == 64) {
					// R147: the world's own trees (ordered) reach 256 chunks - levels 0-2 at quality 64 - the files had 64
					exactTreeChunks = 256;
					ExtremeHorizons.LOG.info("settings file from an older version: exactTreeChunks moved to the new default (256)");
				}
			} catch (IOException e) {
				ExtremeHorizons.LOG.warn("could not read {}", f, e);
			}
		}
		save();
	}

	/** every setting, one per line (bug reports) */
	public String describe() {
		StringBuilder sb = new StringBuilder();
		for (var e : getters.entrySet()) {
			sb.append(e.getKey()).append('=').append(e.getValue().get()).append('\n');
		}
		return sb.toString();
	}

	public void save() {
		Path f = file();
		try {
			Files.createDirectories(f.getParent());
			try (Writer w = Files.newBufferedWriter(f, StandardCharsets.UTF_8)) {
				w.write("# Extreme Horizons settings. Also changeable in game: /eh set <key> <value>\n");
				w.write("configVersion=" + CONFIG_VERSION + "\n");
				for (var e : getters.entrySet()) {
					w.write(e.getKey() + "=" + e.getValue().get() + "\n");
				}
			}
		} catch (IOException e) {
			ExtremeHorizons.LOG.warn("could not write {}", f, e);
		}
	}
}
