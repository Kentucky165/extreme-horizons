package dev.extremehorizons.harness;

import com.mojang.blaze3d.platform.NativeImage;
import dev.extremehorizons.ExtremeHorizons;
import dev.extremehorizons.core.EhConfig;
import dev.extremehorizons.world.LodManager;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.LevelStorageSource;

/**
 * Script-driven test harness. Inert unless {@code <gameDir>/eh-harness/script.txt} exists at startup; the file is
 * renamed to script.running immediately so a later normal launch never runs it again.
 *
 * One command per line, '#' comments. Commands block until done:
 *   world <id> <seed> [keeplod]  create a fresh world (deletes an old one with that id, and its LOD data unless keeplod)
 *   leave                        save and quit to the title screen
 *   zoom <factor>                field of view divided by factor (1 = normal), to inspect distant LODs
 *   open <id>                    join an existing world
 *   waitworld [sec]              wait until the player is in the world and terrain around is built
 *   wait <sec>                   wait wall-clock seconds
 *   rd <chunks>                  vanilla render distance (client + integrated server)
 *   cmd <command...>             run a server command as the player (no leading slash)
 *   tp x y z yaw pitch           teleport (spectator flight stays put)
 *   look yaw pitch               set view direction
 *   set key=value                change an Extreme Horizons config value at runtime
 *   waitlod <sec> [label]        wait until LOD generation/meshing/upload is idle; logs the elapsed time
 *   waitexact <sec> [label]      wait until exact generation around the camera is done and the LOD rebuilt
 *   zoom <factor>                divide the field of view (like a zoom mod; 1 = off)
 *   key <binding> [down|up]      hold / release a key binding by name (e.g. zoomify.key.zoom)
 *   surfcheck [radius]           seed generation's surface heights (cell blending off / on) vs the server's real chunks
 *   jfr start | jfr stop <name>  JDK Flight Recorder profile of what runs in between, saved as <name>.jfr
 *   waitzoom <sec> [label]       wait until every node the current zoom wants is on the GPU; logs the time
 *   shot <name>                  save a screenshot (png) to the output dir
 *   perf <sec> <label>           record frame times (cpu frame, lod gpu/cpu) and write a summary line
 *   fly dx dz speed sec          move horizontally at speed blocks/s along (dx,dz) for sec seconds
 *   flybg dx dz speed sec        the same, in the background (the next commands run meanwhile)
 *   fullscreen                   toggle fullscreen like F11
 *   winsize w h                  windowed mode at w x h (a resize)
 *   log <text>                   write a line to the results log
 *   quit                         write DONE and close the game
 */
public final class Harness {
	private static Harness instance;
	private jdk.jfr.Recording jfr;
	private volatile boolean srvWatchOn;
	private final java.util.concurrent.ConcurrentHashMap<String, Integer> srvStacks = new java.util.concurrent.ConcurrentHashMap<>();

	private final Path dir;
	private final Path out;
	private final List<String> lines;
	private int pc = 0;
	private StepAccess current;
	/** steps that run every tick alongside the script (e.g. a flight during a perf window) */
	private final List<Step> background = new ArrayList<>();
	private boolean finished;
	private final long startNanos = System.nanoTime();

	private Harness(Path dir, List<String> lines) {
		this.dir = dir;
		this.out = dir.resolve("out");
		this.lines = lines;
	}

	public static boolean active() {
		return instance != null && !instance.finished;
	}

	public static void init() {
		Path dir = Minecraft.getInstance() == null
			? Path.of("eh-harness")
			: Minecraft.getInstance().gameDirectory.toPath().resolve("eh-harness");
		Path script = dir.resolve("script.txt");
		if (!Files.isRegularFile(script)) {
			return;
		}
		try {
			Path running = dir.resolve("script.running");
			Files.move(script, running, StandardCopyOption.REPLACE_EXISTING);
			List<String> lines = Files.readAllLines(running, StandardCharsets.UTF_8);
			instance = new Harness(dir, lines);
			dev.extremehorizons.gen.structure.StructureModel.DEBUG_UNDRAWN = true;
			Files.createDirectories(instance.out);
			instance.log("harness started, " + lines.size() + " lines");
			ClientTickEvents.END_CLIENT_TICK.register(mc -> instance.tick(mc));
		} catch (IOException e) {
			ExtremeHorizons.LOG.error("harness init failed", e);
		}
	}

	public Path outDir() {
		return out;
	}

	/** any thread: write a text file to the output folder of a running harness */
	public static void dump(String name, String text) {
		Path dir = outDirOrNull();
		if (dir != null) {
			try {
				Files.writeString(dir.resolve(name), text, java.nio.charset.StandardCharsets.UTF_8);
			} catch (Exception ignored) {
			}
		}
	}

	/** the running harness' output folder, or null */
	public static Path outDirOrNull() {
		return instance == null ? null : instance.out;
	}

	public void log(String msg) {
		double t = (System.nanoTime() - startNanos) / 1e9;
		String line = String.format(Locale.ROOT, "[%8.2f] %s", t, msg);
		ExtremeHorizons.LOG.info("[harness] {}", msg);
		try {
			Files.writeString(out.resolve("log.txt"), line + "\n", StandardCharsets.UTF_8,
				StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException ignored) {
		}
	}

	public void result(String line) {
		log("RESULT " + line);
		try {
			Files.writeString(out.resolve("results.txt"), line + "\n", StandardCharsets.UTF_8,
				StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException ignored) {
		}
	}

	private void tick(Minecraft mc) {
		if (finished) {
			return;
		}
		try {
			mc.options.pauseOnLostFocus = false;
			if (mc.screen instanceof net.minecraft.client.gui.screens.AccessibilityOnboardingScreen) {
				mc.options.onboardAccessibility = false;
				mc.setScreen(new TitleScreen());
			}
			// in a world with no screen: hold the invisible input shield (see InputShield)
			if (mc.level != null && mc.player != null && mc.screen == null) {
				mc.setScreen(new InputShield());
			}
			background.removeIf(b -> b.step(mc));
			// a few cheap steps may complete in one tick
			for (int guard = 0; guard < 8 && !finished; guard++) {
				if (current == null) {
					if (pc >= lines.size()) {
						current = parse("quit");
					} else {
						String raw = lines.get(pc++).trim();
						if (raw.isEmpty() || raw.startsWith("#")) {
							continue;
						}
						log("> " + raw);
						current = parse(raw);
					}
				}
				if (current.step(mc)) {
					current = null;
				} else {
					break;
				}
			}
		} catch (Throwable t) {
			StringWriter sw = new StringWriter();
			t.printStackTrace(new PrintWriter(sw));
			log("ERROR " + sw);
			current = parse("quit");
		}
	}

	interface StepAccess {
		boolean step(Minecraft mc);
	}

	private interface Step extends StepAccess {
		boolean step(Minecraft mc);
	}

	/** harness: server block changes by old -> new block (step "blockstats start|stop") */
	public static volatile java.util.concurrent.ConcurrentHashMap<String, Integer> blockStats;

	/** harness: sections meshed without light data, (section pos * 2 + layer) (step "meshlight start|report") */
	public static volatile java.util.concurrent.ConcurrentHashMap<Long, Integer> meshLightMissing;

	/** harness: hash uploaded meshes (step "hashes on") */
	/** harness bobforce: {bob, walk distance} forced into the camera's view bob (GameRendererMixin), null = off */
	public static volatile float @org.jspecify.annotations.Nullable [] forceBob;
	public static volatile boolean slotHashes;

	private StepAccess parse(String raw) {
		String[] a = raw.split("\\s+");
		String op = a[0].toLowerCase(Locale.ROOT);
		return switch (op) {
			// world <name> <seed> [keeplod] [preset=<id>] (a world preset other than the normal one, e.g. bigglobe:bigglobe)
			case "world" -> worldStep(a[1], Long.parseLong(a[2]), java.util.Arrays.asList(a).contains("keeplod"),
				java.util.Arrays.stream(a).filter(x -> x.startsWith("preset=")).map(x -> x.substring(7)).findFirst().orElse(null));
			case "leave" -> leaveStep();
			// hashes on: hash every uploaded mesh (gpuverify, meshhash need it). Off by default: hashing by block names
			// cost the render thread up to a few ms per frame and made upload spikes in stutter runs that players never get
			// lightverify on|off|report: compare every client light snapshot with the light map in full
			case "lightverify" -> mc -> {
				if (a[1].equals("report")) {
					result("lightstats " + dev.extremehorizons.light.LightStats.report());
					result("lightverify snapshots=" + dev.extremehorizons.light.TrackedLayerMap.snapshots.get() + " mismatches="
						+ dev.extremehorizons.light.TrackedLayerMap.mismatches.get() + " rebuilds=" + dev.extremehorizons.light.TrackedLayerMap.rebuilds.get()
						+ String.format(java.util.Locale.ROOT, " avg %.3f ms max %.2f ms changed/snapshot %.1f",
							dev.extremehorizons.light.TrackedLayerMap.nanos.get() / 1e6 / Math.max(1, dev.extremehorizons.light.TrackedLayerMap.snapshots.get()),
							dev.extremehorizons.light.TrackedLayerMap.maxNanos.get() / 1e6,
							dev.extremehorizons.light.TrackedLayerMap.changedTotal.get() / (double) Math.max(1, dev.extremehorizons.light.TrackedLayerMap.snapshots.get())));
				} else {
					dev.extremehorizons.light.TrackedLayerMap.verify = a[1].equals("on");
				}
				return true;
			};
			case "lightcmp" -> mc -> {
				// client light vs the integrated server's light, section by section, within the render distance
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				int rd = mc.options.getEffectiveRenderDistance() - 1;
				int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
				long sections = 0, diffSky = 0, diffBlock = 0, missing = 0;
				for (int dz = -rd; dz <= rd; dz++) {
					for (int dx = -rd; dx <= rd; dx++) {
						if (mc.level.getChunkSource().getChunk(pcx + dx, pcz + dz, false) == null) {
							continue;
						}
						for (int sy = mc.level.getMinSectionY(); sy <= mc.level.getMaxSectionY(); sy++) {
							var sp = net.minecraft.core.SectionPos.of(pcx + dx, sy, pcz + dz);
							for (int layer = 0; layer < 2; layer++) {
								var ll = layer == 0 ? net.minecraft.world.level.LightLayer.SKY : net.minecraft.world.level.LightLayer.BLOCK;
								var c = mc.level.getLightEngine().getLayerListener(ll).getDataLayerData(sp);
								var sv = sl.getLightEngine().getLayerListener(ll).getDataLayerData(sp);
								if (c == null || sv == null) {
									if ((c == null) != (sv == null)) {
										missing++;
									}
									continue;
								}
								if (!java.util.Arrays.equals(c.getData(), sv.getData())) {
									if (layer == 0) {
										diffSky++;
									} else {
										diffBlock++;
									}
								}
							}
							sections++;
						}
					}
				}
				result(String.format(Locale.ROOT, "lightcmp %s: sections %d, sky differs %d, block differs %d, one side missing %d",
					a.length > 1 ? a[1] : "", sections, diffSky, diffBlock, missing));
				return true;
			};
			case "meshlight" -> mc -> {
				if (a[1].equals("start")) {
					meshLightMissing = new java.util.concurrent.ConcurrentHashMap<>();
				} else if (meshLightMissing != null) {
					// meshed without data, but the engine has data for it now: the mesh was built in a gap (wrong light)
					long total = meshLightMissing.size(), hasNow = 0, inLoaded = 0;
					for (var e : meshLightMissing.entrySet()) {
						var sp = net.minecraft.core.SectionPos.of(e.getKey());
						if (mc.level.getChunkSource().getChunk(sp.x(), sp.z(), false) == null) {
							continue;
						}
						for (var layer : net.minecraft.world.level.LightLayer.values()) {
							if ((e.getValue() & (1 << layer.ordinal())) == 0) {
								continue;
							}
							inLoaded++;
							if (mc.level.getLightEngine().getLayerListener(layer).getDataLayerData(sp) != null) {
								hasNow++;
							}
						}
					}
					result("meshlight " + (a.length > 2 ? a[2] : "") + ": meshed without light data " + total + ", still loaded " + inLoaded
						+ ", engine has data for them now " + hasNow);
					meshLightMissing = null;
				}
				return true;
			};
			case "blockstats" -> mc -> {
				if (a[1].equals("start")) {
					blockStats = new java.util.concurrent.ConcurrentHashMap<>();
				} else if (blockStats != null) {
					StringBuilder sb = new StringBuilder();
					blockStats.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(25)
						.forEach(e -> sb.append(String.format(Locale.ROOT, "%8d %s%n", e.getValue(), e.getKey())));
					log("block changes from the server:\n" + sb);
					blockStats = null;
				}
				return true;
			};
			case "hashes" -> mc -> {
				slotHashes = a.length < 2 || a[1].equals("on");
				return true;
			};
			case "jfr" -> mc -> {
				// profile (JDK Flight Recorder, "profile" settings): jfr start | jfr stop <name>
				try {
					if (a[1].equals("start")) {
						try {
							// deep stacks (Big Globe's scripts nest far beyond the default 64 frames)
							java.lang.management.ManagementFactory.getPlatformMBeanServer().invoke(
								new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"), "jfrConfigure",
								new Object[] {new String[] {"stackdepth=2048"}}, new String[] {String[].class.getName()});
						} catch (Throwable t) {
							log("jfr stack depth: " + t);
						}
						jfr = new jdk.jfr.Recording(jdk.jfr.Configuration.getConfiguration("profile"));
						if (a.length > 2 && a[2].equals("classes")) {
							// every class load with its thread and duration (first-use loads on the render thread = hitches)
							jfr.enable("jdk.ClassLoad").withThreshold(java.time.Duration.ZERO).withoutStackTrace();
							jfr.enable("jdk.ClassDefine").withoutStackTrace();
						}
						if (a.length > 2 && a[2].equals("fine")) {
							// 1 ms sampling: enough samples inside a single 10-20 ms hitch to see what it was
							jfr.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1));
							jfr.enable("jdk.NativeMethodSample").withPeriod(java.time.Duration.ofMillis(1));
						}
						jfr.start();
					} else if (jfr != null) {
						jfr.stop();
						jfr.dump(outDirOrNull().resolve(a.length > 2 ? a[2] + ".jfr" : "profile.jfr"));
						jfr.close();
						jfr = null;
					}
				} catch (Throwable t) {
					log("jfr failed: " + t);
				}
				return true;
			};
			case "srvwatch" -> mc -> {
				// srvwatch start | stop <name>: stacks of the server thread whenever a tick has run for over 500 ms
				if (a[1].equals("start")) {
					srvWatchOn = true;
					srvStacks.clear();
					var server = mc.getSingleplayerServer();
					Thread st = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("Server thread")).findFirst().orElse(null);
					Thread w = new Thread(() -> {
						int lastTick = -1;
						long since = System.nanoTime();
						while (srvWatchOn && st != null) {
							try {
								Thread.sleep(20);
							} catch (InterruptedException e) {
								return;
							}
							int t = server.getTickCount();
							if (t != lastTick) {
								lastTick = t;
								since = System.nanoTime();
								continue;
							}
							if (System.nanoTime() - since < 500_000_000L) {
								continue;
							}
							StringBuilder sb = new StringBuilder();
							int n = 0;
							for (StackTraceElement e : st.getStackTrace()) {
								String c = e.getClassName();
								sb.append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(e.getMethodName()).append(" < ");
								if (++n >= 22) {
									break;
								}
							}
							srvStacks.merge(sb.toString(), 1, Integer::sum);
							// and whoever is waiting for the server's chunks from another thread
							for (var en : Thread.getAllStackTraces().entrySet()) {
								if (en.getKey() == st) {
									continue;
								}
								StackTraceElement[] fr = en.getValue();
								boolean waits = false;
								for (int i = 0; i < Math.min(fr.length, 30); i++) {
									if (fr[i].getClassName().endsWith("ServerChunkCache") && fr[i].getMethodName().equals("getChunk")) {
										waits = true;
										break;
									}
								}
								if (!waits) {
									continue;
								}
								StringBuilder rq = new StringBuilder("REQ[" + en.getKey().getName().replaceAll("[0-9]+", "#") + "] ");
								int k = 0;
								for (StackTraceElement e : fr) {
									String c = e.getClassName();
									rq.append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(e.getMethodName()).append(" < ");
									if (++k >= 26) {
										break;
									}
								}
								srvStacks.merge(rq.toString(), 1, Integer::sum);
							}
						}
					}, "eh-server-watch");
					w.setDaemon(true);
					w.start();
				} else {
					srvWatchOn = false;
					StringBuilder out = new StringBuilder("== server thread inside ticks longer than 500 ms (20 ms samples)\n");
					srvStacks.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(30)
						.forEach(e -> out.append(String.format(java.util.Locale.ROOT, "%5d %s%n", e.getValue(), e.getKey())));
					try {
						java.nio.file.Files.writeString(outDirOrNull().resolve((a.length > 2 ? a[2] : "server") + ".txt"), out);
					} catch (java.io.IOException e) {
						log("srvwatch dump failed: " + e);
					}
				}
				return true;
			};
			case "hasmethod" -> mc -> {
				// hasmethod <class> <name part>: did a mixin's handler land in the class (reflection)
				try {
					long n = java.util.Arrays.stream(Class.forName(a[1]).getDeclaredMethods()).filter(m -> m.getName().contains(a[2])).count();
					result("hasmethod " + a[1] + " " + a[2] + ": " + n);
				} catch (ReflectiveOperationException e) {
					result("hasmethod failed: " + e);
				}
				return true;
			};
			case "quadheight" -> mc -> {
				// quadheight: the uploaded LOD quads by level and by section height relative to the camera (64-block steps
				// of the section's middle, +-), from the section records of every built node
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				var m = dev.extremehorizons.world.LodManager.get();
				if (r == null || m == null) {
					return true;
				}
				int[] mir = r.sectionMirror();
				double camY = mc.gameRenderer.getMainCamera().position().y;
				long[][] byLevel = new long[dev.extremehorizons.data.Levels.MAX_LEVELS][33];
				for (int slot = 0; slot < dev.extremehorizons.render.LodRenderer.MAX_SLOTS; slot++) {
					int o = slot * 12;
					int lvl = mir[o + 3] & 15;
					long q = (mir[o + 5] & 0xFFFF) + (mir[o + 5] >>> 16) + (mir[o + 6] & 0xFFFF) + (mir[o + 6] >>> 16) + (mir[o + 7] & 0xFFFF)
						+ (mir[o + 7] >>> 16) + mir[o + 8];
					if (q == 0) {
						continue;
					}
					double mid = mir[o + 1] + 16.0 * (1 << lvl);
					int b = (int) Math.max(-16, Math.min(16, Math.floor((mid - camY) / 64.0)));
					byLevel[lvl][b + 16] += q;
				}
				StringBuilder sb = new StringBuilder("quadheight (k quads per 64 blocks above/below the camera):");
				for (int l = 0; l < byLevel.length; l++) {
					long tot = java.util.Arrays.stream(byLevel[l]).sum();
					if (tot == 0) {
						continue;
					}
					sb.append(" | L").append(l).append(" total ").append(tot / 1000).append("k:");
					for (int b = 0; b < 33; b++) {
						if (byLevel[l][b] > 0) {
							sb.append(' ').append((b - 16) * 64).append('=').append(byLevel[l][b] / 1000);
						}
					}
				}
				result(sb.toString());
				return true;
			};
			case "packstats" -> mc -> {
				result("packstats " + a[1] + ": packed " + dev.extremehorizons.core.ChunkPrecompress.packed.get() + " written packed "
					+ dev.extremehorizons.core.ChunkPrecompress.used.get() + " check failed " + dev.extremehorizons.core.ChunkPrecompress.checkFailed.get());
				return true;
			};
			case "stacks" -> mc -> {
				// stacks start <thread name prefix> [ms] | stacks stop <name>: every few ms the stacks of the matching
				// threads, parked ones included (what a wait waits on), counted per distinct stack
				if (a[1].equals("start")) {
					stackSampler = new StackSampler(a[2], a.length > 3 ? Long.parseLong(a[3]) : 50);
				} else if (stackSampler != null) {
					try {
						java.nio.file.Files.writeString(outDirOrNull().resolve((a.length > 2 ? a[2] : "stacks") + ".txt"), stackSampler.stop());
					} catch (java.io.IOException e) {
						log("stacks dump failed: " + e);
					}
					stackSampler = null;
				}
				return true;
			};
			case "hitch" -> mc -> {
				// hitch sampler: hitch start | hitch stop <name> (stacks of the render thread inside long frames)
				// hitch start <ms> all: the frame profiler (every frame's samples, written per perf run as prof-<label>.txt)
				if (a[1].equals("start")) {
					dev.extremehorizons.core.FrameStats.hitchNs = (a.length > 2 ? Long.parseLong(a[2]) : 20) * 1_000_000L;
					dev.extremehorizons.core.FrameStats.profileAll = a.length > 3 && a[3].equals("all");
					dev.extremehorizons.core.FrameStats.startHitchSampler();
				} else {
					try {
						java.nio.file.Files.writeString(outDirOrNull().resolve((a.length > 2 ? a[2] : "hitches") + ".txt"),
							dev.extremehorizons.core.FrameStats.stopHitchSampler());
					} catch (java.io.IOException e) {
						log("hitch dump failed: " + e);
					}
				}
				return true;
			};
			case "key" -> mc -> {
				// hold or release a key binding by its name (mods' keys too), e.g. key zoomify.key.zoom down
				boolean down = a.length < 3 || a[2].equalsIgnoreCase("down");
				for (net.minecraft.client.KeyMapping km : mc.options.keyMappings) {
					if (km.getName().equals(a[1])) {
						km.setDown(down);
						return true;
					}
				}
				log("no key binding " + a[1]);
				return true;
			};
			case "zoom" -> mc -> {
				dev.extremehorizons.core.LodHooks.debugZoom = Float.parseFloat(a[1]);
				return true;
			};
			case "open" -> openStep(a[1]);
			case "openforce" -> mc -> {
				// openforce <world> (R150): open a world from whatever screen is up (quick play would) - the startup-problem
				// block must leave it again
				mc.createWorldOpenFlows().openWorld(a[1], () -> mc.setScreen(new TitleScreen()));
				log("opening world " + a[1] + " (forced)");
				return true;
			};
			case "where" -> mc -> {
				result("where: level " + (mc.level != null) + ", screen " + (mc.screen == null ? "none" : mc.screen.getClass().getSimpleName()));
				return true;
			};
			case "waitworld" -> waitWorldStep(a.length > 1 ? Double.parseDouble(a[1]) : 120);
			case "wait" -> waitStep(Double.parseDouble(a[1]));
			case "rd" -> mc -> {
				mc.options.renderDistance().set(Integer.parseInt(a[1]));
				return true;
			};
			case "cmd" -> cmdStep(raw.substring(raw.indexOf(' ') + 1));
			case "tp" -> cmdStep(String.format(Locale.ROOT, "tp @s %s %s %s %s %s", a[1], a[2], a[3], a[4], a[5]));
			case "look" -> mc -> {
				if (mc.player != null) {
					mc.player.setYRot(Float.parseFloat(a[1]));
					mc.player.setXRot(Float.parseFloat(a[2]));
					mc.player.yRotO = mc.player.getYRot();
					mc.player.xRotO = mc.player.getXRot();
				}
				return true;
			};
			case "set" -> mc -> {
				String[] kv = a[1].split("=", 2);
				EhConfig.get().set(kv[0], kv[1]);
				dev.extremehorizons.ui.EhCommands.applySideEffects(kv[0]);
				log("config " + kv[0] + "=" + kv[1]);
				return true;
			};
			case "waitlod" -> waitLodStep(Double.parseDouble(a[1]), a.length > 2 ? a[2] : "lod");
			case "waitexact" -> waitExactStep(Double.parseDouble(a[1]), a.length > 2 ? a[2] : "exact");
			case "waitzoom" -> waitZoomStep(Double.parseDouble(a[1]), a.length > 2 ? a[2] : "zoom");
			case "shot" -> shotStep(a[1]);
			case "burst" -> burstStep(Integer.parseInt(a[1]), a[2]);
			case "ticketpace" -> mc -> {
				result("ticketpace held " + dev.extremehorizons.core.TicketPace.held + " moves, " + dev.extremehorizons.core.TicketPace.jumps + " jumps");
				return true;
			};
			case "fading" -> mc -> {
				var m = LodManager.get();
				result("fading " + (m == null ? "-" : m.fadingNow() + " now, " + m.fadesStarted + " started, " + m.fadeRepeats + " again within 5 s ("
					+ m.fadeRepeatsOut + " fading out again)"));
				return true;
			};
			case "perf" -> new PerfStep(this, Double.parseDouble(a[1]), a[2]);
			case "fly" -> flyStep(Double.parseDouble(a[1]), Double.parseDouble(a[2]), Double.parseDouble(a[3]), Double.parseDouble(a[4]));
			case "flycircle" -> flyCircleStep(Double.parseDouble(a[1]), Double.parseDouble(a[2]), Double.parseDouble(a[3]));
			case "waitreal" -> waitRealStep(Double.parseDouble(a[1]), a.length > 2 ? a[2] : "real", a.length > 3 ? Double.parseDouble(a[3]) : 0);
			case "chunkwatch" -> chunkWatchStep(a[1], a.length > 2 ? a[2] : "chunks");
			case "detailwatch" -> detailWatchStep(a[1], a.length > 2 ? a[2] : "detail");
			case "forestnear" -> mc -> {
				LodManager m = LodManager.get();
				var cp = mc.gameRenderer.getMainCamera().position();
				log(m == null ? "forestnear: no LOD world" : m.forestNear(cp.x, cp.z, Double.parseDouble(a[1])));
				return true;
			};
			case "neardiag" -> mc -> {
				LodManager m = LodManager.get();
				var cp = mc.gameRenderer.getMainCamera().position();
				log(m == null ? "neardiag: no LOD world" : m.nearDiag(cp.x, cp.z, Double.parseDouble(a[1])));
				return true;
			};
			case "tpview" -> {
				// tpview <biome text> <dx> <dz> <ymin> <ymax> [tries]: a camera in that biome with a long view - candidate columns
				// around (player + dx, dz), each the middle of its tallest air run in [ymin, ymax], 16 horizontal rays through Big
				// Globe's raw terrain (500 blocks at most); the column and direction that see farthest win. Own thread (raw chunks)
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicReference<String> cmd = new java.util.concurrent.atomic.AtomicReference<>();
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var server = mc.getSingleplayerServer();
						var sl = server.getLevel(mc.level.dimension());
						String want = a[1];
						var origin = mc.player.blockPosition().offset(Integer.parseInt(a[2]), 0, Integer.parseInt(a[3]));
						int ymin = Integer.parseInt(a[4]), ymax = Integer.parseInt(a[5]), tries = a.length > 6 ? Integer.parseInt(a[6]) : 12;
						boolean findOnly = a[a.length - 1].equals("find"); // log the spot, stay (no chunks generated there)
						Thread t = new Thread(() -> {
							try {
								var found = server.submit(() -> sl.findClosestBiome3d(h -> h.unwrapKey().map(k -> k.identifier().toString().contains(want)).orElse(false),
									origin, 6400, 32, 64)).join();
								if (found == null) {
									log("tpview: no biome matching " + want);
									return;
								}
								int fx = found.getFirst().getX(), fz = found.getFirst().getZ();
								double best = -1;
								int[] bestAt = null;
								java.util.Random rnd = new java.util.Random(fx * 31L + fz);
								for (int k = 0; k < tries; k++) {
									int x = fx + (k == 0 ? 0 : rnd.nextInt(97) - 48), z = fz + (k == 0 ? 0 : rnd.nextInt(97) - 48);
									int bLo = -1, bHi = -2, lo = -1;
									for (int y = ymin; y <= ymax + 1; y++) {
										var b = y <= ymax ? dev.extremehorizons.compat.bigglobe.BigGlobeCompat.rawBlock(sl, x, y, z) : null;
										for (int w = 0; b == null && y <= ymax && w < 100; w++) {
											Thread.sleep(200); // structures still being looked up
											b = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.rawBlock(sl, x, y, z);
										}
										boolean air = b != null && b.isAir();
										if (air && lo < 0) {
											lo = y;
										} else if (!air && lo >= 0) {
											if (y - 1 - lo > bHi - bLo) {
												bLo = lo;
												bHi = y - 1;
											}
											lo = -1;
										}
									}
									if (bLo < 0 || bHi - bLo < 12) {
										continue;
									}
									int cy = (bLo + bHi) / 2;
									for (int r = 0; r < 16; r++) {
										double ang = r * Math.PI / 8;
										double dxr = -Math.sin(ang), dzr = Math.cos(ang); // minecraft yaw: 0 = +z, 90 = -x
										int dist = 0;
										for (int d = 4; d <= 500; d += 4) {
											var b = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.rawBlock(sl, x + (int) Math.round(dxr * d), cy, z + (int) Math.round(dzr * d));
											if (b == null || !b.isAir() && b.getFluidState().isEmpty()) {
												break;
											}
											dist = d;
										}
										// a view across the cavern, not along a wall: the share of the two neighbours counts too
										if (dist > best) {
											best = dist;
											bestAt = new int[] {x, cy, z, r * 360 / 16};
										}
									}
								}
								if (bestAt == null) {
									log("tpview: no open cavern near " + fx + " " + fz);
									return;
								}
								log("tpview " + found.getSecond().unwrapKey().map(q -> q.identifier().toString()).orElse("?") + " at " + bestAt[0] + " " + bestAt[1] + " "
									+ bestAt[2] + " yaw " + bestAt[3] + ": " + (int) best + " blocks of air ahead");
								cmd.set(String.format(java.util.Locale.ROOT, "tp @s %d %d %d %d 4", bestAt[0], bestAt[1], bestAt[2], bestAt[3]));
								lastViewYaw = bestAt[3];
							} catch (Throwable e) {
								log("tpview failed: " + e);
							} finally {
								done.set(true);
							}
						}, "EH harness tpview");
						t.setDaemon(true);
						t.start();
					}
					if (!done.get()) {
						return false;
					}
					String c = cmd.get();
					if (c != null && !a[a.length - 1].equals("find")) {
						serverCommand(mc, c);
					}
					return true;
				};
			}
			case "lookview" -> mc -> {
				// lookview <yaw offset> <pitch>: relative to the direction tpview chose
				if (mc.player != null) {
					mc.player.setYRot(lastViewYaw + Float.parseFloat(a[1]));
					mc.player.setXRot(Float.parseFloat(a[2]));
					mc.player.yRotO = mc.player.getYRot();
					mc.player.xRotO = mc.player.getXRot();
				}
				return true;
			};
			case "tpcavern" -> mc -> {
				// tpcavern <biome text> <dx> <dz> <yaw> <pitch>: the nearest such biome around (player + dx, dz), then into the
				// middle of the tallest air run of that column (generated): a camera inside a fresh nether cavern
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				String want = a[1];
				var origin = mc.player.blockPosition().offset(Integer.parseInt(a[2]), 0, Integer.parseInt(a[3]));
				var found = server.submit(() -> sl.findClosestBiome3d(h -> h.unwrapKey().map(k -> k.identifier().toString().contains(want)).orElse(false),
					origin, 6400, 32, 64)).join();
				if (found == null) {
					log("tpcavern: no biome matching " + want);
					return true;
				}
				int x = found.getFirst().getX(), z = found.getFirst().getZ();
				int[] best = server.submit(() -> {
					var ch = sl.getChunk(x >> 4, z >> 4);
					var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
					int bLo = -1, bHi = -2, lo = -1;
					for (int y = 80; y <= sl.getMaxY(); y++) {
						boolean air = y < sl.getMaxY() && ch.getBlockState(pos.set(x, y, z)).isAir();
						if (air && lo < 0) {
							lo = y;
						} else if (!air && lo >= 0) {
							if (y - 1 - lo > bHi - bLo) {
								bLo = lo;
								bHi = y - 1;
							}
							lo = -1;
						}
					}
					return new int[] {bLo, bHi};
				}).join();
				if (best[0] < 0) {
					log("tpcavern: no air at " + x + " " + z);
					return true;
				}
				int y = (best[0] + best[1]) / 2;
				serverCommand(mc, String.format(java.util.Locale.ROOT, "tp @s %d %d %d %s %s", x, y, z, a[4], a[5]));
				log("tpcavern " + found.getSecond().unwrapKey().map(k -> k.identifier().toString()).orElse("?") + " at " + x + " " + y + " " + z + " (air "
					+ best[0] + ".." + best[1] + ")");
				return true;
			};
			case "status" -> mc -> {
				// status <name>: one timeline line - LOD queue and arena (used / capacity), the server's ticks (average and
				// worst of the last 100), the nether decoration counters
				var server = mc.getSingleplayerServer();
				long worst = 0;
				if (server != null) {
					for (long t : server.getTickTimesNanos()) {
						worst = Math.max(worst, t);
					}
				}
				LodManager m = LodManager.get();
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				log(String.format(Locale.ROOT, "status %s: shown %d, upgrades pending %d | server tick avg %.1f ms worst %.0f ms | arena %d of %d quads%s | %s | %s", a[1],
					m == null ? 0 : m.shownCount(), m == null ? 0 : m.upgradesPending(),
					server == null ? 0 : server.getCurrentSmoothedTickTime(), worst / 1e6, r == null ? 0 : r.arena().used(), r == null ? 0 : r.arena().capacity(),
					r == null ? "" : " grown " + r.arena().grows + "x", m == null ? "no LOD world" : m.statsLine(),
					dev.extremehorizons.compat.bigglobe.BigGlobeCompat.LOADED ? dev.extremehorizons.compat.bigglobe.BigGlobeCompat.decorStats() : ""));
				return true;
			};
			case "startsat" -> mc -> {
				// startsat <x> <z>: the structure starts reaching that block's chunk, the LODs' lookup and Big Globe's own
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				int bx = Integer.parseInt(a[1]), bz = Integer.parseInt(a[2]);
				String r = "";
				for (int t = 0; t < 50; t++) {
					r = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.startsAt(sl, bx >> 4, bz >> 4);
					if (!r.contains("ours pending")) {
						break;
					}
					try {
						Thread.sleep(200);
					} catch (InterruptedException e) {
						break;
					}
				}
				result(r);
				return true;
			};
			case "forcegrow" -> {
				// forcegrow <seconds>: the loaded tree markers ticked every server tick until none are left or time is up (the
				// settled areas' chunks do not tick, so their trees never grew)
				long[] until = {0};
				int[] last = {-1};
				yield mc -> {
					var server = mc.getSingleplayerServer();
					var sl = server.getLevel(mc.level.dimension());
					if (until[0] == 0) {
						until[0] = System.currentTimeMillis() + (long) (Double.parseDouble(a[1]) * 1000);
					}
					int n = server.submit(() -> dev.extremehorizons.compat.bigglobe.BigGlobeCompat.tickMarkers(sl)).join();
					if (n != last[0] && (n == 0 || System.currentTimeMillis() % 10000 < 60)) {
						log("forcegrow: " + n + " markers");
					}
					last[0] = n;
					if (n == 0 || System.currentTimeMillis() > until[0]) {
						log("forcegrow done: " + n + " markers left");
						return true;
					}
					return false;
				};
			}
			case "foghold" -> mc -> {
				// foghold on|off: the fog of the next frame kept (the same fog for a real-chunk view as for the LOD view)
				if (a[1].equals("on")) {
					dev.extremehorizons.core.FogBridge.holdNext = true;
				} else {
					dev.extremehorizons.core.FogBridge.held = null;
				}
				return true;
			};
			case "mixinaudit" -> mc -> {
				// mixinaudit: every mixin target class loaded now (R146): a hook whose class loads only later (a Sodium or Iris
				// class used under a shader pack) fails here instead of mid-game; failures are in the log as mixin errors
				try {
					org.spongepowered.asm.mixin.MixinEnvironment.getCurrentEnvironment().audit();
					log("mixinaudit done (sodium " + dev.extremehorizons.core.ModVersions.sodium() + ", 0.9 path " + dev.extremehorizons.core.ModVersions.SODIUM_09 + ")");
				} catch (Throwable t) {
					log("mixinaudit FAILED " + t);
				}
				return true;
			};
			case "snowfold" -> mc -> {
				// snowfold on|off: thin snow folded into the ground at every level (R146) or kept as a block of its own at the
				// coarse levels (before); set it before the world opens (the coarse column cache does not know the switch)
				dev.extremehorizons.ingest.RealOverlay.debugNoSnowFold = !a[1].equals("on");
				log("snowfold " + a[1]);
				return true;
			};
			case "magenta" -> mc -> {
				// magenta on|off: LOD fragments solid magenta (flicker maps: LOD pixels inside the real chunks)
				dev.extremehorizons.render.LodRenderer.debugMagenta = a[1].equals("on");
				return true;
			};
			case "overhangs" -> mc -> {
				// overhangs on|off (R149): predicted overhangs along cliffs (SeedNodeGenerator.overhangs); set before the world opens
				dev.extremehorizons.gen.SeedNodeGenerator.debugNoOverhangs = !a[1].equals("on");
				return true;
			};
			case "icecurtains" -> mc -> {
				// icecurtains on|off (R149): frozen-water faces on chunk borders (GreedyMesher.iceCurtains), for meshes built from now on
				dev.extremehorizons.mesh.GreedyMesher.debugNoIceCurtains = !a[1].equals("on");
				return true;
			};
			case "edgewalls" -> mc -> {
				// edgewalls on|off|stats (R149): dark walls where caves meet the loaded chunks' edge (world/EdgeWalls)
				if (a[1].equals("stats")) {
					var m = LodManager.get();
					result(m == null ? "edgewalls: no LOD world" : m.edgeWallStats());
				} else {
					dev.extremehorizons.world.EdgeWalls.debugOff = !a[1].equals("on");
				}
				return true;
			};
			case "zoomangle" -> mc -> {
				// zoomangle <w> (R149): weight of the angle from the view's centre in a zoom node's build order (1.5 before)
				dev.extremehorizons.world.ZoomRefiner.setAngleWeight(Double.parseDouble(a[1]));
				return true;
			};
			case "zoomtrees" -> mc -> {
				// zoomtrees exact|near (R149): level 0-2 nodes past exactTreeChunks (a zoom's) with the world's own trees (as before) or the stand-ins
				LodManager.debugZoomExactTrees = a[1].equals("exact");
				return true;
			};
			case "lodfaces" -> mc -> {
				// lodfaces on|off (R149): LOD fragments coloured by face direction (lod.fsh debug mode 4)
				dev.extremehorizons.render.LodRenderer.debugFaces = a[1].equals("on");
				return true;
			};
			case "nolodwater" -> mc -> {
				// nolodwater on|off: the LOD water is not drawn (vanilla path)
				dev.extremehorizons.render.LodRenderer.debugNoLodWater = a[1].equals("on");
				return true;
			};
			case "debuglight" -> mc -> {
				dev.extremehorizons.render.LodRenderer.debugLight = a[1].equals("on");
				return true;
			};
			case "bgtint" -> mc -> {
				// bgtint: Big Globe's grass / foliage colour under the player at heights around the ground
				int x = mc.player.getBlockX(), z = mc.player.getBlockZ();
				int g = mc.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
				int[] ys = {g - 1, g + 4, g + 8, g + 12, g + 16, g + 24};
				int[][] c = dev.extremehorizons.compat.bigglobe.BigGlobeTints.colours(mc.level.dimension(), x, z, ys);
				StringBuilder sb = new StringBuilder("bgtint " + x + " " + z + " ground " + g + ":");
				for (int i = 0; c != null && i < ys.length; i++) {
					sb.append(String.format(Locale.ROOT, " y%+d grass %06X foliage %06X;", ys[i] - g, c[i][0], c[i][1]));
				}
				result(sb.toString());
				return true;
			};
			case "layercov" -> mc -> {
				// layercov <x0> <z0> <size> <levels, e.g. 0,2,4> <y0> <y1>: per level, how much of the patch has something in y0..y1
				// - really (level-0 columns), in the level's sample columns, in its built LOD voxels (the End's void clouds)
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				for (String l : a[4].split(",")) {
					log(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.layerCoverage(sl, Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]),
						Integer.parseInt(l), Integer.parseInt(a[5]), Integer.parseInt(a[6])));
				}
				return true;
			};
			case "pickraw" -> mc -> {
				// pickraw <cols> <rows> [max]: a grid of rays from the camera through Big Globe's raw terrain (the exact blocks,
				// loaded or not): the first non-air block and its distance per grid point (row by row, top first)
				int cols = Integer.parseInt(a[1]), rows = Integer.parseInt(a[2]);
				double max = a.length > 3 ? Double.parseDouble(a[3]) : 3000;
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				var cam = mc.gameRenderer.getMainCamera();
				double fov = Math.toRadians(mc.options.fov().get());
				double aspect = (double) mc.getWindow().getWidth() / mc.getWindow().getHeight();
				double t = Math.tan(fov / 2);
				var from = cam.position();
				StringBuilder sb = new StringBuilder("pickraw " + cols + "x" + rows + " from " + from + ":");
				for (int r = 0; r < rows; r++) {
					sb.append("\n ");
					for (int c = 0; c < cols; c++) {
						double fx = (c + 0.5) / cols, fy = (r + 0.5) / rows;
						org.joml.Vector3f d = new org.joml.Vector3f((float) ((fx * 2 - 1) * t * aspect), (float) ((1 - fy * 2) * t), -1f).normalize();
						cam.rotation().transform(d);
						String what = "-";
						for (double dist = 1; dist < max; dist += 0.5) {
							int x = (int) Math.floor(from.x + d.x * dist), y = (int) Math.floor(from.y + d.y * dist), z = (int) Math.floor(from.z + d.z * dist);
							if (y < sl.getMinY() || y >= sl.getMaxY()) {
								if ((y < sl.getMinY()) == (d.y < 0)) {
									break;
								}
								continue;
							}
							var st = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.rawBlock(sl, x, y, z);
							if (st != null && !st.isAir()) {
								what = st.getBlock().getDescriptionId().replace("block.minecraft.", "").replace("block.bigglobe.", "bg:") + "@" + (int) dist + "y" + y;
								break;
							}
						}
						sb.append(String.format(Locale.ROOT, " %-28s", what));
					}
				}
				log(sb.toString());
				return true;
			};
			case "pick" -> mc -> {
				// pick <fx> <fy>: what the real world has under that point of the screen (fractions of width / height)
				double fx = Double.parseDouble(a[1]), fy = Double.parseDouble(a[2]);
				var cam = mc.gameRenderer.getMainCamera();
				double fov = Math.toRadians(mc.options.fov().get());
				double aspect = (double) mc.getWindow().getWidth() / mc.getWindow().getHeight();
				double t = Math.tan(fov / 2);
				org.joml.Vector3f d = new org.joml.Vector3f((float) ((fx * 2 - 1) * t * aspect), (float) ((1 - fy * 2) * t), -1f).normalize();
				cam.rotation().transform(d);
				var from = cam.position();
				// march: out of the solid rock the spectator camera may be in, then to the first block face in sight
				var p = new net.minecraft.core.BlockPos.MutableBlockPos();
				boolean leftRock = false;
				String what = "nothing within 400 (or not loaded)";
				for (double dist = 0; dist < 400; dist += 0.2) {
					p.set(Math.floor(from.x + d.x * dist), Math.floor(from.y + d.y * dist), Math.floor(from.z + d.z * dist));
					if (!mc.level.isLoaded(p)) {
						what = "not loaded at " + p.toShortString() + " dist " + String.format(Locale.ROOT, "%.1f", dist);
						break;
					}
					var st = mc.level.getBlockState(p);
					boolean open = st.isAir() || !st.getFluidState().isEmpty() || st.getCollisionShape(mc.level, p).isEmpty();
					if (!leftRock) {
						leftRock = open;
						continue;
					}
					if (!st.isAir()) {
						what = st + " at " + p.toShortString() + " dist " + String.format(Locale.ROOT, "%.1f", dist);
						break;
					}
				}
				if (a.length > 3 && a[3].equals("sec")) {
					// pick fx fy sec: also the coverage state of the chunk there
					int cx = p.getX() >> 4, cz = p.getZ() >> 4;
					what += " | chunk " + cx + "," + cz + ": " + dev.extremehorizons.compat.SodiumCompat.debugColumn(cx, cz).replaceAll(" -?[0-9]+:e", "")
						+ " | mask " + dev.extremehorizons.render.VanillaCoverage.debugMask(cx, cz);
				}
				result("pick " + fx + " " + fy + ": " + what);
				return true;
			};
			case "segstats" -> mc -> {
				// segstats <from mark> <to mark> | segstats print <name>: shader invocations between two GPU marks
				if (a[1].equals("print")) {
					long n = Math.max(1, dev.extremehorizons.core.GpuMarks.statFrames);
					result(String.format(java.util.Locale.ROOT, "segstats %s: %d frames, fs %.2fM vs %.2fM prims %.2fM a frame", a[2],
						dev.extremehorizons.core.GpuMarks.statFrames, dev.extremehorizons.core.GpuMarks.statFs / 1e6 / n,
						dev.extremehorizons.core.GpuMarks.statVs / 1e6 / n, dev.extremehorizons.core.GpuMarks.statPrims / 1e6 / n));
				} else {
					dev.extremehorizons.core.GpuMarks.statsFrom = java.util.Arrays.asList(dev.extremehorizons.core.GpuMarks.POINTS).indexOf(a[1]);
					dev.extremehorizons.core.GpuMarks.statsTo = java.util.Arrays.asList(dev.extremehorizons.core.GpuMarks.POINTS).indexOf(a[2]);
				}
				dev.extremehorizons.core.GpuMarks.statFrames = 0;
				dev.extremehorizons.core.GpuMarks.statFs = 0;
				dev.extremehorizons.core.GpuMarks.statVs = 0;
				dev.extremehorizons.core.GpuMarks.statPrims = 0;
				return true;
			};
			case "regions" -> mc -> {
				// regions <name>: quads drawn per LOD level (opaque, masked, water) and plants, last read-back frame
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				if (r != null) {
					int[] c = r.lastCounters;
					StringBuilder sb = new StringBuilder("regions " + a[1] + ":");
					for (int l = 0; l < dev.extremehorizons.render.LodRenderer.REGIONS / 3; l++) {
						sb.append(String.format(java.util.Locale.ROOT, " L%d %dk/%dk/%dk", l, c[dev.extremehorizons.render.LodRenderer.REGION_QUADS + l * 3] / 1000,
							c[dev.extremehorizons.render.LodRenderer.REGION_QUADS + 1 + l * 3] / 1000, c[dev.extremehorizons.render.LodRenderer.REGION_QUADS + 2 + l * 3] / 1000));
					}
					sb.append(" plants ").append(c[dev.extremehorizons.render.LodRenderer.REGION_QUADS + dev.extremehorizons.render.LodRenderer.PLANT_REGION] / 1000).append('k');
					// night 2: the section cull's commands per level (opaque/masked/water) - the per-quad cull runs a subgroup each
					sb.append(" | commands:");
					long all = 0;
					for (int l = 0; l < dev.extremehorizons.render.LodRenderer.REGIONS / 3; l++) {
						sb.append(String.format(java.util.Locale.ROOT, " L%d %d/%d/%d", l, c[l * 3], c[l * 3 + 1], c[l * 3 + 2]));
						all += c[l * 3] + c[l * 3 + 1] + c[l * 3 + 2];
					}
					sb.append(" total ").append(all);
					sb.append(String.format(java.util.Locale.ROOT, " | per-quad cull: %d commands rewritten, %d draw nothing (with cullstats)", c[55], c[54]));
					result(sb.toString());
				}
				return true;
			};
			case "dhvariant" -> mc -> {
				// dhvariant <n>: compile-time variant of the opaque LOD fragment stage, from the next "shaders" load
				dev.extremehorizons.compat.iris.IrisDhPath.debugFsVariant(Integer.parseInt(a[1]));
				return true;
			};
			case "dhdebug" -> mc -> {
				dev.extremehorizons.compat.iris.IrisDhPath.debugBits(Integer.parseInt(a[1]));
				return true;
			};
			case "waterstat" -> mc -> {
				// waterstat reset | read <label>: the shaderpack path's LOD opaque / water pass calls
				var P = dev.extremehorizons.compat.iris.IrisDhPath.class;
				if (a[1].equals("read")) {
					result("waterstat " + (a.length > 2 ? a[2] : "") + ": opaque calls " + dev.extremehorizons.compat.iris.IrisDhPath.statOpaqueCalls
						+ " (not prepared " + dev.extremehorizons.compat.iris.IrisDhPath.statOpaqueUnprepared + "), water calls "
						+ dev.extremehorizons.compat.iris.IrisDhPath.statWaterCalls + " (drawn " + dev.extremehorizons.compat.iris.IrisDhPath.statWaterDrawn
						+ ", no prepared frame " + dev.extremehorizons.compat.iris.IrisDhPath.statWaterUnprepared + ")");
				}
				dev.extremehorizons.compat.iris.IrisDhPath.statWaterCalls = 0;
				dev.extremehorizons.compat.iris.IrisDhPath.statWaterDrawn = 0;
				dev.extremehorizons.compat.iris.IrisDhPath.statWaterUnprepared = 0;
				dev.extremehorizons.compat.iris.IrisDhPath.statOpaqueCalls = 0;
				dev.extremehorizons.compat.iris.IrisDhPath.statOpaqueUnprepared = 0;
				return true;
			};
			case "wateralways" -> mc -> {
				// wateralways on|off: the LOD water colour pass drawn without its depth test (shaderpack path)
				dev.extremehorizons.compat.iris.IrisDhPath.debugWaterAlways = a[1].equals("on");
				return true;
			};
			case "nowater" -> mc -> {
				dev.extremehorizons.compat.iris.IrisDhPath.debugNoWater = a[1].equals("on");
				log("LOD water hidden: " + a[1]);
				return true;
			};
			case "adaptive" -> mc -> {
				// adaptive <slack> <nodes> | stats: the unzoomed refinement (D, adaptiveDetail) - its slack and node budget, or
				// what it has split / wants / has ready now
				var m = dev.extremehorizons.world.LodManager.get();
				if (a[1].equals("stats")) {
					result("adaptive " + (m == null ? "-" : m.zoomStats()));
				} else {
					dev.extremehorizons.world.ZoomRefiner.setAdaptive(Double.parseDouble(a[1]), Integer.parseInt(a[2]));
					log("adaptive slack " + a[1] + " nodes " + a[2]);
				}
				return true;
			};
			case "nodecol" -> mc -> {
				// nodecol <x> <z> [levels]: the LOD voxel column at that block as each level's node gets it - generated from
				// the seed, then with the stored real chunks laid over it: runs from the top (material, world y range, sky)
				var m = dev.extremehorizons.world.LodManager.get();
				if (m == null) {
					log("nodecol: no LOD world");
					return true;
				}
				int x = Integer.parseInt(a[1]), z = Integer.parseInt(a[2]);
				int[] lv = a.length > 3 ? java.util.Arrays.stream(a[3].split(",")).mapToInt(Integer::parseInt).toArray() : new int[] {0, 1, 2, 3, 4, 5};
				StringBuilder sb = new StringBuilder("nodecol " + x + " " + z + ":");
				dev.extremehorizons.data.NodeVolume vol = new dev.extremehorizons.data.NodeVolume();
				for (int l : lv) {
					int s = 1 << l, shift = dev.extremehorizons.data.Levels.sectionBlockShift(l);
					int nx = x >> shift, nz = z >> shift;
					vol.shown = true;
					if (!m.predict(l, nx, nz, vol)) {
						sb.append("\n  no prediction");
						break;
					}
					int i = ((x - (nx << shift)) >> l) + 1, j = ((z - (nz << shift)) >> l) + 1;
					sb.append("\n  L").append(l).append(" seed: ").append(columnRuns(vol, i, j, s));
					int replaced = m.overlayForHarness(vol);
					sb.append("\n  L").append(l).append(" real (").append(replaced).append(" columns replaced): ").append(columnRuns(vol, i, j, s));
				}
				log(sb.toString());
				return true;
			};
			case "tpkelp" -> mc -> {
				// tpkelp [height] [yaw] [pitch] [min tries] [max floor depth]: to the nearest chunk whose biome grows kelp and
				// that gets at least that many kelp tries (vanilla's count: a kelp forest), over water no deeper than that
				int above = a.length > 1 ? Integer.parseInt(a[1]) : 40;
				float yaw = a.length > 2 ? Float.parseFloat(a[2]) : 0f, pitch = a.length > 3 ? Float.parseFloat(a[3]) : 35f;
				int minTries = a.length > 4 ? Integer.parseInt(a[4]) : 60, maxDepth = a.length > 5 ? Integer.parseInt(a[5]) : 20;
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				int px = mc.player.blockPosition().getX() >> 4, pz = mc.player.blockPosition().getZ() >> 4;
				int[] found = server.submit(() -> {
					var gen = sl.getChunkSource().getGenerator();
					var rs = sl.getChunkSource().randomState();
					for (int r = 0; r < 400; r += 2) {
						for (int dz = -r; dz <= r; dz += 2) {
							for (int dx = -r; dx <= r; dx += (Math.abs(dz) == r ? 2 : Math.max(2, 2 * r))) {
								int x = ((px + dx) << 4) + 8, z = ((pz + dz) << 4) + 8;
								var biome = sl.getUncachedNoiseBiome(x >> 2, 60 >> 2, z >> 2).value();
								int tries = dev.extremehorizons.gen.Kelp.tries(biome, x, z);
								if (tries < minTries) {
									continue;
								}
								int floor = gen.getBaseHeight(x, z, net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, sl, rs);
								if (floor < sl.getSeaLevel() - 3 && floor >= sl.getSeaLevel() - maxDepth) {
									return new int[] {x, z, tries, floor};
								}
							}
						}
					}
					return null;
				}).join();
				if (found == null) {
					log("tpkelp: no kelp forest found");
					return true;
				}
				log("tpkelp: " + found[2] + " tries a chunk at " + found[0] + " " + found[1] + ", sea floor " + found[3]);
				serverCommand(mc, String.format(Locale.ROOT, "tp @s %d %d %d %.1f %.1f", found[0], mc.level.getSeaLevel() + above, found[1] - 40, yaw, pitch));
				return true;
			};
			case "kelpcheck" -> mc -> {
				// kelpcheck: the loaded real chunks against the prediction (their own biomes and sea floor): kelp columns,
				// their heights, and how the per-chunk counts agree
				var p = new net.minecraft.core.BlockPos.MutableBlockPos();
				int rd = mc.options.renderDistance().get();
				int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
				long realCols = 0, predCols = 0, realBlocks = 0, predBlocks = 0, seaCols = 0, chunks = 0, absDiff = 0, kelpBiomeCols = 0, realOutside = 0;
				// per column of the loaded chunks: the real water depth (0: no sea column) and whether real kelp stands there
				var realDepth = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
				var realKelp = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
				int[] realH = new int[32], predH = new int[32];
				StringBuilder rows = new StringBuilder();
				int sea = mc.level.getSeaLevel();
				for (int dz = -rd; dz <= rd; dz++) {
					for (int dx = -rd; dx <= rd; dx++) {
						var ch = mc.level.getChunkSource().getChunk(pcx + dx, pcz + dz, false);
						if (ch == null) {
							continue;
						}
						int r = 0, q = 0, tries = 0;
						for (int z = 0; z < 16; z++) {
							for (int x = 0; x < 16; x++) {
								int wx = ((pcx + dx) << 4) + x, wz = ((pcz + dz) << 4) + z;
								// (the client has no OCEAN_FLOOR heightmap: down through the water from the sea's top block)
								int floor = sea;
								while (floor > mc.level.getMinY() && !ch.getBlockState(p.set(wx, floor - 1, wz)).getFluidState().isEmpty()
									&& !ch.getBlockState(p).blocksMotion()) {
									floor--;
								}
								if (floor > sea - 3) {
									continue; // (floor = the first block above the sea floor; kelp needs two blocks of water)
								}
								seaCols++;
								realDepth.put(((long) wx << 32) | (wz & 0xFFFFFFFFL), sea - floor);
								var biome = mc.level.getBiome(p.set(wx, floor, wz)).value();
								int t = dev.extremehorizons.gen.Kelp.tries(biome, wx, wz);
								tries = Math.max(tries, t);
								int rh = 0;
								while (floor + rh < sea && ch.getBlockState(p.set(wx, floor + rh, wz)).getBlock() instanceof net.minecraft.world.level.block.KelpPlantBlock
									|| floor + rh < sea && ch.getBlockState(p.set(wx, floor + rh, wz)).getBlock() instanceof net.minecraft.world.level.block.KelpBlock) {
									rh++;
								}
								int ph = dev.extremehorizons.gen.Kelp.height(biome, 1234567L, wx, wz);
								ph = Math.min(ph, sea - 1 - floor);
								if (dev.extremehorizons.gen.Kelp.tries(biome, wx, wz) > 0 || ph > 0) {
									kelpBiomeCols++;
								} else if (rh > 0) {
									realOutside++;
								}
								if (rh > 0) {
									realKelp.add(((long) wx << 32) | (wz & 0xFFFFFFFFL));
									r++;
									realBlocks += rh;
									realH[Math.min(31, rh)]++;
								}
								if (ph > 0) {
									q++;
									predBlocks += ph;
									predH[Math.min(31, ph)]++;
								}
							}
						}
						chunks++;
						realCols += r;
						predCols += q;
						absDiff += Math.abs(r - q);
						if (rows.length() < 1500 && (r > 0 || q > 0)) {
							rows.append(String.format(Locale.ROOT, " [%d,%d tries %d real %d pred %d]", pcx + dx, pcz + dz, tries, r, q));
						}
					}
				}
				// the LOD side: the seed prediction's level 0 nodes over the same columns
				var lm = dev.extremehorizons.world.LodManager.get();
				var mats = dev.extremehorizons.data.MaterialRegistry.get();
				int kStem = mats.idOf(net.minecraft.world.level.block.Blocks.KELP_PLANT.defaultBlockState()), kTop = mats.idOf(net.minecraft.world.level.block.Blocks.KELP.defaultBlockState());
				long[] realBy = new long[4], lodBy = new long[4], colsBy = new long[4];
				long lodKelp = 0, lodOnLand = 0, lodSea = 0;
				if (lm != null) {
					var vol = new dev.extremehorizons.data.NodeVolume();
					int P = dev.extremehorizons.data.NodeVolume.P, PL = dev.extremehorizons.data.NodeVolume.PLANE;
					for (int nz = (pcz - rd) >> 1; nz <= (pcz + rd) >> 1; nz++) {
						for (int nx = (pcx - rd) >> 1; nx <= (pcx + rd) >> 1; nx++) {
							vol.shown = true;
							if (!lm.predict(0, nx, nz, vol)) {
								continue;
							}
							for (int j = 1; j <= 32; j++) {
								for (int i = 1; i <= 32; i++) {
									int wx = (nx << 5) + i - 1, wz = (nz << 5) + j - 1;
									long key = ((long) wx << 32) | (wz & 0xFFFFFFFFL);
									boolean kelp = false, water = false;
									for (int py = 0; py < vol.heightVoxels; py++) {
										int mat = vol.data[j * P + i + py * PL] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
										kelp |= mat == kStem || mat == kTop;
										water |= mat != 0 && mats.classOf(mat) == dev.extremehorizons.data.MaterialRegistry.CLASS_WATER;
									}
									int depth = realDepth.get(key);
									if (water && (depth > 0 || mc.level.getChunkSource().getChunk(wx >> 4, wz >> 4, false) != null)) {
										lodSea++;
									}
									if (depth == 0) {
										if (kelp && mc.level.getChunkSource().getChunk(wx >> 4, wz >> 4, false) != null) {
											lodOnLand++;
										}
										continue;
									}
									int b = depth <= 5 ? 0 : depth <= 10 ? 1 : depth <= 16 ? 2 : 3;
									colsBy[b]++;
									if (realKelp.contains(key)) {
										realBy[b]++;
									}
									if (kelp) {
										lodBy[b]++;
										lodKelp++;
									}
								}
							}
						}
					}
				}
				log(String.format(Locale.ROOT, "RESULT kelplod predicted L0 nodes: kelp cols=%d (real %d) water cols=%d (real sea cols %d) kelp where the real column is no sea: %d | by real water depth 3-5 / 6-10 / 11-16 / 17+: sea cols %s real kelp %s lod kelp %s",
					lodKelp, realCols, lodSea, seaCols, lodOnLand, java.util.Arrays.toString(colsBy), java.util.Arrays.toString(realBy), java.util.Arrays.toString(lodBy)));
				log(String.format(Locale.ROOT, "RESULT kelpcheck chunks=%d seaCols=%d (in kelp biomes with tries: %d) real kelp cols=%d (outside those: %d) predicted=%d | blocks real=%d predicted=%d | per-chunk abs diff=%.1f%n real heights %s%n pred heights %s%n%s",
					chunks, seaCols, kelpBiomeCols, realCols, realOutside, predCols, realBlocks, predBlocks, chunks == 0 ? 0f : absDiff / (float) chunks,
					java.util.Arrays.toString(java.util.Arrays.copyOf(realH, 28)), java.util.Arrays.toString(java.util.Arrays.copyOf(predH, 14)), rows));
				return true;
			};
			case "kelp" -> mc -> {
				// kelp on|off|perblock|stalk: predicted kelp and kelp as its own material (off: this run's new materials and
				// LODs built from now on); perblock / stalk: a quad pair per block, or per stalk (the default)
				if (a[1].equals("perblock") || a[1].equals("stalk")) {
					dev.extremehorizons.mesh.GreedyMesher.debugKelpPerBlock = a[1].equals("perblock");
				} else {
					dev.extremehorizons.gen.Kelp.debugOff = a[1].equals("off");
					dev.extremehorizons.data.MaterialRegistry.debugNoKelp = a[1].equals("off");
				}
				return true;
			};
			case "waterwalls" -> mc -> {
				// waterwalls <x> <z> <radius> <levels>: nodes around that point as they are built (prediction + stored chunks):
				// water voxels with air beside them two or more voxels under their column's water top - a wall of water
				// standing in the sea. The first few with both columns
				var m = dev.extremehorizons.world.LodManager.get();
				if (m == null) {
					return true;
				}
				int cx = Integer.parseInt(a[1]), cz = Integer.parseInt(a[2]), rad = Integer.parseInt(a[3]);
				var mats = dev.extremehorizons.data.MaterialRegistry.get();
				var vol = new dev.extremehorizons.data.NodeVolume();
				int P = dev.extremehorizons.data.NodeVolume.P, PL = dev.extremehorizons.data.NodeVolume.PLANE;
				StringBuilder sb = new StringBuilder("waterwalls:");
				for (String ls : a[4].split(",")) {
					int l = Integer.parseInt(ls), shift = dev.extremehorizons.data.Levels.sectionBlockShift(l), sv = 1 << l;
					int found = 0, nodes = 0;
					for (int nz = (cz - rad) >> shift; nz <= (cz + rad) >> shift; nz++) {
						for (int nx = (cx - rad) >> shift; nx <= (cx + rad) >> shift; nx++) {
							vol.shown = true;
							if (!m.predict(l, nx, nz, vol)) {
								continue;
							}
							int replaced = m.overlayForHarness(vol);
							nodes++;
							for (int j = 1; j <= 32; j++) {
								for (int i = 1; i <= 32; i++) {
									int base = j * P + i, top = -1;
									for (int py = vol.heightVoxels - 1; py >= 0 && top < 0; py--) {
										int mat = vol.data[base + py * PL] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
										if (mat != 0 && mats.classOf(mat) == dev.extremehorizons.data.MaterialRegistry.CLASS_WATER) {
											top = py;
										} else if (mat != 0 && mats.classOf(mat) == dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE) {
											break;
										}
									}
									for (int py = top - 2; py >= 0; py--) {
										int mat = vol.data[base + py * PL] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
										if (mat == 0 || mats.classOf(mat) != dev.extremehorizons.data.MaterialRegistry.CLASS_WATER) {
											break;
										}
										int[] nbs = {base - 1, base + 1, base - P, base + P};
										for (int nb : nbs) {
											if ((vol.data[nb + py * PL] & dev.extremehorizons.data.Voxel.MATERIAL_MASK) == 0) {
												found++;
												if (found <= 3) {
													int wx = (nx << shift) + (i - 1) * sv, wz = (nz << shift) + (j - 1) * sv;
													sb.append(String.format(Locale.ROOT, "%n L%d node %d,%d (%d columns replaced) at %d %d row y %d:%n   water col: %s%n   air col:   %s", l, nx, nz, replaced, wx, wz,
														(vol.worldVoxelBottom() + py) * sv, columnRuns(vol, i, j, sv), columnRuns(vol, nb % P, nb / P, sv)));
												}
												py = -1;
												break;
											}
										}
									}
								}
							}
						}
					}
					sb.append(String.format(Locale.ROOT, "%n L%d: %d nodes, %d water columns with air beside them", l, nodes, found));
				}
				log(sb.toString());
				return true;
			};
			case "waterquads" -> mc -> {
				// waterquads <x> <z> <radius> <levels> [min height]: nodes around that point meshed as they are built: water
				// side faces at least that many voxels tall (a wall of water), with the columns on both sides
				var m = dev.extremehorizons.world.LodManager.get();
				if (m == null) {
					return true;
				}
				int cx = Integer.parseInt(a[1]), cz = Integer.parseInt(a[2]), rad = Integer.parseInt(a[3]);
				int minH = a.length > 5 ? Integer.parseInt(a[5]) : 4;
				var vol = new dev.extremehorizons.data.NodeVolume();
				var mesher = new dev.extremehorizons.mesh.GreedyMesher();
				java.util.List<dev.extremehorizons.mesh.SectionMesh> out = new java.util.ArrayList<>();
				StringBuilder sb = new StringBuilder("waterquads:");
				for (String ls : a[4].split(",")) {
					int l = Integer.parseInt(ls), shift = dev.extremehorizons.data.Levels.sectionBlockShift(l), sv = 1 << l;
					int found = 0, nodes = 0;
					for (int nz = (cz - rad) >> shift; nz <= (cz + rad) >> shift; nz++) {
						for (int nx = (cx - rad) >> shift; nx <= (cx + rad) >> shift; nx++) {
							vol.shown = true;
							if (!m.predict(l, nx, nz, vol)) {
								continue;
							}
							int replaced = m.overlayForHarness(vol);
							nodes++;
							for (int k = 0; k < vol.sections; k++) {
								out.clear();
								mesher.mesh(vol, k, out);
								for (var sm : out) {
									int[] q = sm.quads();
									int start = 0;
									for (int f = 0; f < 6; f++) {
										start += sm.counts()[f];
									}
									for (int i = start; i < start + sm.counts()[6]; i++) {
										int w0 = q[i * 2];
										int face = (w0 >> 25) & 7;
										int x = w0 & 31, y = (w0 >> 5) & 31, z = (w0 >> 10) & 31, du = ((w0 >> 15) & 31) + 1, dv = ((w0 >> 20) & 31) + 1;
										// a tall side face, or a face with the code of the sea's surface (the shaders draw it up to
										// there) on a voxel deep under it
										int wy = ((vol.sectionMin + k) * 32 + y) * sv;
										boolean deepSea = (w0 >>> 28) == dev.extremehorizons.data.Voxel.WATER_AT_SEA && wy < mc.level.getSeaLevel() - 2 - 2 * sv;
										if (!(deepSea || face != 2 && face != 3 && dv >= minH)) {
											continue;
										}
										found++;
										if (found <= 4) {
											int ni = x + 1 + (face == 0 ? -1 : face == 1 ? 1 : 0), nj = z + 1 + (face == 4 ? -1 : face == 5 ? 1 : 0);
											sb.append(String.format(Locale.ROOT, "%n L%d node %d,%d (%d columns replaced) kind %d face %d at %d %d y %d, %d wide %d tall, codes %d / %d:%n   this col:  %s%n   other col: %s",
												l, nx, nz, replaced, sm.kind(), face, (nx << shift) + x * sv, (nz << shift) + z * sv, ((vol.sectionMin + k) * 32 + y) * sv, du, dv, w0 >>> 28, q[i * 2 + 1] >>> 28,
												columnRuns(vol, x + 1, z + 1, sv), columnRuns(vol, ni, nj, sv)));
										}
									}
								}
							}
						}
					}
					sb.append(String.format(Locale.ROOT, "%n L%d: %d nodes, %d tall water side faces", l, nodes, found));
				}
				log(sb.toString());
				return true;
			};
			case "seacut" -> mc -> {
				// seacut new|old: the cave line under water counted from the sea floor (R113) or from the water's surface as
				// before - chunks stored and LODs built from now on
				boolean old = a[1].equals("old");
				dev.extremehorizons.ingest.ChunkIngestor.debugSeaSurfaceCut = old;
				dev.extremehorizons.ingest.RealOverlay.debugSeaSurfaceCut = old;
				return true;
			};
			case "ao" -> mc -> {
				// ao on|off|mesh|nomesh: the LODs' ambient occlusion drawn or not (the path without a shaderpack);
				// mesh / nomesh: in the meshes built from now on (relod with saveLods=false)
				if (a[1].equals("mesh") || a[1].equals("nomesh")) {
					dev.extremehorizons.mesh.GreedyMesher.debugNoAo = a[1].equals("nomesh");
				} else {
					dev.extremehorizons.render.LodRenderer.debugNoAo = a[1].equals("off");
				}
				return true;
			};
			case "capskirt" -> mc -> {
				// capskirt on|off: the cap's wall along node edges (R109 A/B; meshes built from now on: relod)
				dev.extremehorizons.mesh.GreedyMesher.debugNoCapSkirt = a[1].equals("off");
				return true;
			};
			case "seapick" -> mc -> {
				// seapick <fx> <fy> [y]: where the ray through that point of the screen (fractions of width / height, no
				// zoom) meets the plane y (default: the sea's surface), and the LOD nodes there and 24 blocks before / behind
				double fx = Double.parseDouble(a[1]), fy = Double.parseDouble(a[2]);
				double py = a.length > 3 ? Double.parseDouble(a[3]) : mc.level.getSeaLevel() - 0.11;
				var cam = mc.gameRenderer.getMainCamera();
				double fov = Math.toRadians(mc.options.fov().get());
				double aspect = (double) mc.getWindow().getWidth() / mc.getWindow().getHeight();
				double t = Math.tan(fov / 2);
				org.joml.Vector3f d = new org.joml.Vector3f((float) ((fx * 2 - 1) * t * aspect), (float) ((1 - fy * 2) * t), -1f).normalize();
				cam.rotation().transform(d);
				var from = cam.position();
				var m = dev.extremehorizons.world.LodManager.get();
				if (d.y >= 0 || m == null) {
					log("seapick: the ray does not come down");
					return true;
				}
				double k = (py - from.y) / d.y;
				double hx = from.x + d.x * k, hz = from.z + d.z * k, hd = Math.sqrt(d.x * d.x + d.z * d.z);
				StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "seapick %.3f %.3f: hits y %.2f at %.1f %.1f, %.0f blocks out%n", fx, fy, py, hx, hz, k));
				for (int o = -24; o <= 24; o += 24) {
					double qx = hx + d.x / hd * o, qz = hz + d.z / hd * o;
					sb.append(String.format(Locale.ROOT, " at %.0f %.0f (%+d along the ray):%n", qx, qz, o)).append(m.describeAt(qx, qz));
				}
				log(sb.toString());
				return true;
			};
			case "nodesat" -> mc -> {
				var m = dev.extremehorizons.world.LodManager.get();
				var cp = mc.gameRenderer.getMainCamera().position();
				log("nodes at the camera:\n" + (m == null ? "-" : m.describeAt(cp.x, cp.z)));
				return true;
			};
			case "cavestate" -> mc -> {
				var m = dev.extremehorizons.world.LodManager.get();
				result("cavestate mode " + dev.extremehorizons.core.LodHooks.lastCaveMode() + " (" + dev.extremehorizons.core.LodHooks.caveDebug() + ") | "
					+ (m == null ? "-" : m.caveStats()));
				return true;
			};
			case "genstats" -> mc -> {
				result("genstats " + dev.extremehorizons.core.GenOrder.stats() + " | budget " + dev.extremehorizons.core.CpuBudget.stats() + " | "
					+ dev.extremehorizons.core.GenStepStats.report() + " | " + dev.extremehorizons.core.ParallelSteps.stats());
				if (a.length > 1 && a[1].equals("reset")) {
					dev.extremehorizons.core.GenStepStats.reset();
				}
				return true;
			};
			case "flyground" -> {
				// flyground dx dz speed sec height: in the background, like flybg, but always `height` blocks over the
				// generator's ground ahead (an elytra flight; flybg at one height ran into mountains: cave mode)
				// (R152: the ground of the whole route is read before the flight starts - read as the flight went, the
				// generator's getBaseHeight on the render thread was a 9 ms tick every 16 blocks: most of the 1% low)
				yield flyGroundStep(Double.parseDouble(a[1]), Double.parseDouble(a[2]), Double.parseDouble(a[3]), Double.parseDouble(a[4]),
					Double.parseDouble(a[5]));
			}
			case "flybg" -> {
				Step mover = flyStep(Double.parseDouble(a[1]), Double.parseDouble(a[2]), Double.parseDouble(a[3]), Double.parseDouble(a[4]));
				yield mc -> {
					background.add(mover);
					return true;
				};
			}
			case "spin" -> {
				// spin <degrees a second> <seconds>: the camera turns (yaw) in the background, the position stays
				double rate = Double.parseDouble(a[1]), sec = Double.parseDouble(a[2]);
				long[] t0 = {0};
				float[] yaw0 = {0};
				Step mover = mc -> {
					if (mc.player == null) {
						return true;
					}
					if (t0[0] == 0) {
						t0[0] = System.nanoTime();
						yaw0[0] = mc.player.getYRot();
					}
					double el = (System.nanoTime() - t0[0]) / 1e9;
					float yaw = (float) (yaw0[0] + rate * Math.min(el, sec));
					mc.player.setYRot(yaw);
					mc.player.yRotO = yaw;
					return el >= sec;
				};
				yield mc -> {
					background.add(mover);
					return true;
				};
			}
			case "log" -> mc -> {
				log(raw.substring(raw.indexOf(' ') + 1));
				return true;
			};
			case "bgspawns" -> bgSpawnsStep(Integer.parseInt(a[1]), Integer.parseInt(a[2]));
			case "bgshapes" -> {
				// bgshapes <dist> <side> [shared]
				dev.extremehorizons.compat.bigglobe.BigGlobeCompat.debugSharedGrowth = a.length > 3 && a[3].equals("shared");
				yield bgShapesStep(Integer.parseInt(a[1]), Integer.parseInt(a[2]));
			}
			case "bugcapture" -> mc -> {
				// what the J key does: screenshots + info into <game>/extremehorizons/bugs/<time>/
				dev.extremehorizons.ui.BugCapture.start(mc);
				log("bug capture started");
				return true;
			};
			case "tpground" -> mc -> {
				// tpground <x> <z> <height above the ground> <yaw> <pitch>: the server generates the chunk if needed
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				int x = Integer.parseInt(a[1]), z = Integer.parseInt(a[2]);
				var c = sl.getChunk(x >> 4, z >> 4);
				int g = c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
				String cmd = String.format(Locale.ROOT, "tp @s %d %d %d %s %s", x, g + Integer.parseInt(a[3]), z, a[4], a[5]);
				serverCommand(mc, cmd);
				log("tpground ground " + g + ": " + cmd);
				return true;
			};
			case "probecol" -> mc -> {
				// probecol <x> <z> <ymin> <ymax>: the client's blocks in that column as runs (top first)
				int x = Integer.parseInt(a[1]), z = Integer.parseInt(a[2]), y0 = Integer.parseInt(a[3]), y1 = Integer.parseInt(a[4]);
				StringBuilder sb = new StringBuilder("probecol " + x + " " + z + ":");
				String last = null;
				int runTop = y1;
				var p = new net.minecraft.core.BlockPos.MutableBlockPos();
				for (int y = y1; y >= y0 - 1; y--) {
					String n = y < y0 ? "END" : mc.level.getBlockState(p.set(x, y, z)).getBlock().getDescriptionId().replace("block.minecraft.", "").replace("block.", "");
					if (!n.equals(last)) {
						if (last != null) {
							sb.append(' ').append(last).append(' ').append(runTop).append("..").append(y + 1);
						}
						last = n;
						runTop = y;
					}
				}
				log(sb.toString());
				return true;
			};
			case "nodebench" -> {
				// nodebench <nodes per level> <levels, e.g. 0,2,4> [threads] [offset blocks east]: builds that many nodes per level
				// in a spiral (fresh ground, offset from the player) on that many threads, as workers would (no upload);
				// logs ms per node (wall and per thread) and the phase breakdown (core.BuildPhases)
				int per = Integer.parseInt(a[1]);
				int[] levels = java.util.Arrays.stream(a[2].split(",")).mapToInt(Integer::parseInt).toArray();
				int threads = a.length > 3 ? Integer.parseInt(a[3]) : 16;
				int offset = a.length > 4 ? Integer.parseInt(a[4]) : 0;
				java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<String>> job = new java.util.concurrent.atomic.AtomicReference<>();
				yield mc -> {
					if (job.get() == null) {
						LodManager m = LodManager.get();
						if (m == null) {
							log("nodebench: no LOD world");
							return true;
						}
						int px = mc.player.blockPosition().getX() + offset, pz = mc.player.blockPosition().getZ();
						job.set(java.util.concurrent.CompletableFuture.supplyAsync(() -> nodeBench(m, per, levels, threads, px, pz)));
						return false;
					}
					if (!job.get().isDone()) {
						return false;
					}
					log(job.get().join());
					return true;
				};
			}
			case "realcheck" -> {
				// realcheck <radius in nodes> <levels>: around the player, every node the real chunks cover built from them
				// alone and with generation + overlay; the surface (main kind) meshes must be the same
				int rad = Integer.parseInt(a[1]);
				int[] levels = java.util.Arrays.stream(a[2].split(",")).mapToInt(Integer::parseInt).toArray();
				java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<String>> job = new java.util.concurrent.atomic.AtomicReference<>();
				yield mc -> {
					if (job.get() == null) {
						LodManager m = LodManager.get();
						if (m == null) {
							log("realcheck: no LOD world");
							return true;
						}
						int px = mc.player.blockPosition().getX(), pz = mc.player.blockPosition().getZ();
						job.set(java.util.concurrent.CompletableFuture.supplyAsync(() -> realCheck(m, rad, levels, px, pz)));
						return false;
					}
					if (!job.get().isDone()) {
						return false;
					}
					result(job.get().join());
					return true;
				};
			}
			case "meshcheck" -> {
				// meshcheck <nodes per level> <levels> [offset blocks east]: each node meshed with GreedyMesher's fast path
				// and with every voxel visited; the meshes must be the same int for int, in the same order
				int per = Integer.parseInt(a[1]);
				int[] levels = java.util.Arrays.stream(a[2].split(",")).mapToInt(Integer::parseInt).toArray();
				int offset = a.length > 3 ? Integer.parseInt(a[3]) : 0;
				java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<String>> job = new java.util.concurrent.atomic.AtomicReference<>();
				yield mc -> {
					if (job.get() == null) {
						LodManager m = LodManager.get();
						if (m == null) {
							log("meshcheck: no LOD world");
							return true;
						}
						int px = mc.player.blockPosition().getX() + offset, pz = mc.player.blockPosition().getZ();
						job.set(java.util.concurrent.CompletableFuture.supplyAsync(() -> meshCheck(m, per, levels, px, pz)));
						return false;
					}
					if (!job.get().isDone()) {
						return false;
					}
					result(job.get().join());
					return true;
				};
			}
			case "bandcheck" -> {
				// bandcheck <nodes per level> <levels> [offset blocks east]: each node built with a band volume and at full
				// height; every section's quads must be the same (NodeVolume.band is lossless)
				int per = Integer.parseInt(a[1]);
				int[] levels = java.util.Arrays.stream(a[2].split(",")).mapToInt(Integer::parseInt).toArray();
				int offset = a.length > 3 ? Integer.parseInt(a[3]) : 0;
				java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<String>> job = new java.util.concurrent.atomic.AtomicReference<>();
				yield mc -> {
					if (job.get() == null) {
						LodManager m = LodManager.get();
						if (m == null) {
							log("bandcheck: no LOD world");
							return true;
						}
						int px = mc.player.blockPosition().getX() + offset, pz = mc.player.blockPosition().getZ();
						job.set(java.util.concurrent.CompletableFuture.supplyAsync(() -> bandCheck(m, per, levels, px, pz)));
						return false;
					}
					if (!job.get().isDone()) {
						return false;
					}
					result(job.get().join());
					return true;
				};
			}
			case "matdump" -> mc -> {
				// matdump: every LOD material that emits light or renders emissive, with the shaderpack material it maps to
				var mats = dev.extremehorizons.data.MaterialRegistry.get();
				var ids = dev.extremehorizons.compat.IrisCompat.blockIds();
				StringBuilder sb = new StringBuilder("matdump (id state class emission emissive packListed dhMaterial)");
				for (int i = 1; i < mats.count(); i++) {
					var st = mats.stateOf(i);
					if (st == null) {
						continue;
					}
					boolean emissive;
					try {
						emissive = st.emissiveRendering(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO);
					} catch (RuntimeException e) {
						emissive = false;
					}
					if (st.getLightEmission() > 0 || emissive) {
						sb.append(String.format(Locale.ROOT, "%n  %d %s class %d emission %d emissive %s listed %s dh %d", i, st, mats.classes()[i], st.getLightEmission(),
							emissive, ids == null ? "n/a" : ids.containsKey(st), dev.extremehorizons.render.MaterialTable.dhMaterialOf(st, ids)));
					}
				}
				log(sb.toString());
				return true;
			};
			case "treering" -> mc -> {
				// treering: per ring of client chunks around the player (chebyshev distance), the share of columns
				// whose top block is leaves, and Big Globe's tree markers still waiting there (server)
				int rd = mc.options.renderDistance().get() + 1;
				int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
				long[] cols = new long[rd + 1], leafy = new long[rd + 1];
				int[] chunks = new int[rd + 1];
				var bp = new net.minecraft.core.BlockPos.MutableBlockPos();
				for (int dz = -rd; dz <= rd; dz++) {
					for (int dx = -rd; dx <= rd; dx++) {
						int d = Math.max(Math.abs(dx), Math.abs(dz));
						var c = mc.level.getChunkSource().getChunk(pcx + dx, pcz + dz, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
						if (c == null) {
							continue;
						}
						chunks[d]++;
						for (int z = 0; z < 16; z++) {
							for (int x = 0; x < 16; x++) {
								int y = c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
								cols[d]++;
								if (c.getBlockState(bp.set(x, y, z)).is(net.minecraft.tags.BlockTags.LEAVES)) {
									leafy[d]++;
								}
							}
						}
					}
				}
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				int[] markers = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.markerRings(sl, pcx, pcz, rd);
				StringBuilder sb = new StringBuilder("treering (ring: chunks, leafy columns %, waiting markers)");
				for (int d = 0; d <= rd; d++) {
					sb.append(String.format(Locale.ROOT, "%n  %2d: %4d %5.1f%% %d", d, chunks[d], cols[d] == 0 ? 0 : 100.0 * leafy[d] / cols[d], markers == null ? -1 : markers[d]));
				}
				log(sb.toString());
				return true;
			};
			case "bgcolfind" -> mc -> {
				// bgcolfind <column value id> <radius> <step> <min> [max]: Big Globe columns around the player where it is above min
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				log(dev.extremehorizons.compat.bigglobe.BigGlobeProbe.find(sl, a[1], (int) mc.player.getX(), (int) mc.player.getZ(), Integer.parseInt(a[2]),
					Integer.parseInt(a[3]), Double.parseDouble(a[4]), a.length > 5 ? Integer.parseInt(a[5]) : 20));
				return true;
			};
			case "foliagereal" -> mc -> {
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				log(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.foliageReal(sl, (int) mc.player.getX(), (int) mc.player.getZ(), Integer.parseInt(a[1])));
				return true;
			};
			case "foliagecheck" -> mc -> {
				// foliagecheck <n> [reach]: Big Globe foliage of n x n chunks around the player, structure overrides within 24 vs reach
				if (a.length > 2) {
					dev.extremehorizons.compat.bigglobe.BigGlobeCompat.foliageCheckReach(Integer.parseInt(a[2]));
				}
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				log(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.foliageCheck(sl, (int) mc.player.getX(), (int) mc.player.getZ(), Integer.parseInt(a[1])));
				return true;
			};
			case "bgoldrandom" -> mc -> {
				// bgoldrandom on|off: exact-forest trees all grown with their marker's random (A/B for the cone trees)
				dev.extremehorizons.compat.bigglobe.BigGlobeCompat.oldTreeRandom(a[1].equals("on"));
				log("bgoldrandom " + a[1]);
				return true;
			};
			case "bgoldcanopy" -> mc -> {
				// bgoldcanopy on|off: the far canopy from the first model's crowns (A/B); nodes built after this use it
				dev.extremehorizons.compat.bigglobe.BigGlobeCompat.oldCanopy(a[1].equals("on"));
				log("bgoldcanopy " + a[1]);
				return true;
			};
			case "bgfind" -> mc -> {
				// bgfind <radius> <step>: per tree species the nearest dense Big Globe forest around the player
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				log(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.findForests(sl, (int) mc.player.getX(), (int) mc.player.getZ(), Integer.parseInt(a[1]),
					Integer.parseInt(a[2])));
				return true;
			};
			case "bgstats" -> mc -> {
				log(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.growthStats());
				return true;
			};
			case "bgexactdebug" -> mc -> {
				// bgexactdebug <noStructures 0|1> <eagerOverrides 0|1>
				dev.extremehorizons.compat.bigglobe.BigGlobeCompat.exactTreesDebug(a[1].equals("1"), a[2].equals("1"));
				log("bgexactdebug noStructures " + a[1] + " eagerOverrides " + a[2]);
				return true;
			};
			case "farcheck" -> farCheckStep(Integer.parseInt(a[1]), Integer.parseInt(a[2]), a.length > 3 ? a[3] : "3,4,5", false, false);
			// farcheck3d <dist> <side> [levels]: the same patch, every visible voxel compared (3D dimensions)
			case "farcheck3d" -> farCheckStep(Integer.parseInt(a[1]), Integer.parseInt(a[2]), a.length > 3 ? a[3] : "0,2", true,
				a.length > 4 && a[4].equals("settle"));
			// settle <side> [maxSeconds]: load side x side chunks at the player (and around), tick them until Big Globe's
			// tree markers there have grown, compare nothing (a later farcheck3d there reads them from the save)
			case "settle" -> farCheckStep(0, Integer.parseInt(a[1]), "0", true, true, a.length > 2 ? Integer.parseInt(a[2]) : 240, true);
			// srvgen <status> <side> <cap> [offsetChunks] [hash]: hash = also a digest of every generated chunk (mod parity)
			case "srvgen" -> srvGenStep(a[1], Integer.parseInt(a[2]), Integer.parseInt(a[3]), a.length > 4 ? Integer.parseInt(a[4]) : 200,
				a.length > 5 && a[5].equals("hash"));
			case "genbench" -> genBenchStep(a.length > 1 ? Integer.parseInt(a[1]) : EhConfig.get().threads);
			case "surfcheck" -> surfCheckStep(a.length > 1 ? Integer.parseInt(a[1]) : 8);
			case "tpsite" -> tpSiteStep(a[1], a.length > 2 ? Integer.parseInt(a[2]) : 0, a.length > 3 ? Integer.parseInt(a[3]) : 120,
				a.length > 4 ? Integer.parseInt(a[4]) : 90);
			case "tpcore" -> mc -> {
				// tpcore <biome text> [above] [yaw] [pitch] [radius] (R152): teleport over the middle of a patch of that biome AT THE
				// SURFACE (the seed sampler's ground and the biome just over it: Terralith's biomes are 3D, tpbiome found them
				// under the sea or in the air), 5 x 5 chunks of it around, on land
				var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
				if (ctx == null) {
					log("tpcore: no seed context");
					return true;
				}
				String want = a[1];
				int above = a.length > 2 ? Integer.parseInt(a[2]) : 40;
				float yaw = a.length > 3 ? Float.parseFloat(a[3]) : 0f, pitch = a.length > 4 ? Float.parseFloat(a[4]) : 50f;
				int radius = a.length > 5 ? Integer.parseInt(a[5]) : 8000;
				var sampler = ctx.sampler();
				int sea = ctx.seaLevel;
				int ox = mc.player.getBlockX(), oz = mc.player.getBlockZ();
				java.util.function.BiPredicate<Integer, Integer> is = (x, z) -> {
					int h = sampler.surface(x, z, 1);
					if (h < sea) {
						return false;
					}
					return sampler.biome(x, h + 1, z).unwrapKey().map(k -> k.identifier().toString().contains(want)).orElse(false);
				};
				int[] hit = null, partial = null;
				int partialScore = 0;
				// rings of 64-block steps outwards: the nearest patch first (else the best partial patch: small biomes)
				search:
				for (int ring = 0; ring * 64 <= radius; ring++) {
					for (int i = -ring; i <= ring; i++) {
						for (int j = -ring; j <= ring; j++) {
							if (Math.max(Math.abs(i), Math.abs(j)) != ring) {
								continue;
							}
							int x = ox + i * 64, z = oz + j * 64;
							if (!is.test(x, z)) {
								continue;
							}
							int score = 0;
							for (int dz = -32; dz <= 32; dz += 16) {
								for (int dx = -32; dx <= 32; dx += 16) {
									score += is.test(x + dx, z + dz) ? 1 : 0;
								}
							}
							if (score == 25) {
								hit = new int[] {x, z};
								break search;
							}
							if (score > partialScore) {
								partialScore = score;
								partial = new int[] {x, z};
							}
						}
					}
				}
				if (hit == null && partialScore >= 12) {
					hit = partial;
					log("tpcore: only a partial patch of " + want + " (" + partialScore + "/25)");
				}
				if (hit == null) {
					log("tpcore: no patch of " + want + " within " + radius);
					result("tpcore " + want + ": none");
					return true;
				}
				int h = sampler.surface(hit[0], hit[1], 1);
				serverCommand(mc, String.format(java.util.Locale.ROOT, "tp @s %d %d %d %.1f %.1f", hit[0], h + above, hit[1], yaw, pitch));
				result("tpcore " + want + " at " + hit[0] + " " + h + " " + hit[1]);
				return true;
			};
			case "tpbiome", "tpbiome3d" -> mc -> {
				// tpbiome <text> [height above ground] [yaw] [pitch]: teleport above the nearest biome whose id contains text
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				String want = a[1];
				int above = a.length > 2 ? Integer.parseInt(a[2]) : 60;
				float yaw = a.length > 3 ? Float.parseFloat(a[3]) : 0f, pitch = a.length > 4 ? Float.parseFloat(a[4]) : 20f;
				// [dx] [dz]: search around a point that far from the player instead (a place not loaded yet)
				var origin = a.length > 6 ? mc.player.blockPosition().offset(Integer.parseInt(a[5]), 0, Integer.parseInt(a[6])) : mc.player.blockPosition();
				var found = server.submit(() -> sl.findClosestBiome3d(h -> h.unwrapKey().map(k -> k.identifier().toString().contains(want)).orElse(false),
					origin, 6400, 32, 64)).join();
				if (found == null) {
					log("tpbiome: no biome matching " + want);
					return true;
				}
				var p = found.getFirst();
				// far: sea level, without loading the chunk (it would be there before the shot)
				int y = a.length > 6 ? sl.getSeaLevel() : server.submit(() -> sl.getChunk(p.getX() >> 4, p.getZ() >> 4).getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE,
					p.getX() & 15, p.getZ() & 15)).join();
				if (a[0].equals("tpbiome3d")) {
					// underground biomes (caves): stand where the biome was found, not on the surface above it
					y = p.getY();
				}
				String cmd = String.format(java.util.Locale.ROOT, "tp @s %d %d %d %.1f %.1f", p.getX(), y + above, p.getZ(), yaw, pitch);
				serverCommand(mc, cmd);
				log("tpbiome " + found.getSecond().unwrapKey().map(k -> k.identifier().toString()).orElse("?") + " at " + p.getX() + " " + y + " " + p.getZ());
				return true;
			};
			case "gputimers" -> mc -> {
				// gputimers on|off: GPU timestamps while recording (frame + marks + the LOD pass); off = what a player gets
				// gputimers marks: the frame/phase timestamps only (no LOD pass timer, whose readback blocks)
				boolean on = a[1].equals("on");
				dev.extremehorizons.core.FrameStats.gpuTimers = on || a[1].equals("marks");
				dev.extremehorizons.render.LodRenderer.gpuTiming = on;
				log("gputimers " + a[1]);
				return true;
			};
			case "bgtrees" -> mc -> {
				// bgtrees <radius chunks> [oakR oakC oakH natR natC natH]: the Big Globe LOD tree model vs the real chunks around
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				if (a.length > 7) {
					dev.extremehorizons.compat.bigglobe.BigGlobeCompat.setCrowns(Float.parseFloat(a[2]), Float.parseFloat(a[3]), Float.parseFloat(a[4]),
						Float.parseFloat(a[5]), Float.parseFloat(a[6]), Float.parseFloat(a[7]));
				}
				int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
				int r = Integer.parseInt(a[1]);
				result(server.submit(() -> dev.extremehorizons.compat.bigglobe.BigGlobeCompat.treeCheck(sl, pcx, pcz, r)).join()
					+ (a.length > 7 ? " (crowns " + String.join(" ", java.util.Arrays.copyOfRange(a, 2, 8)) + ")" : ""));
				return true;
			};
			case "chunkcmp" -> {
				// chunkcmp <dx> <dz> [n]: n x n chunks from the player's chunk + (dx, dz): Big Globe's level-0 LOD columns
				// against the real chunks block by block (they are generated / loaded on the server)
				int n = a.length > 3 ? Integer.parseInt(a[3]) : 1;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var server = mc.getSingleplayerServer();
						var dim = mc.level.dimension();
						int pcx = (mc.player.getBlockX() >> 4) + Integer.parseInt(a[1]), pcz = (mc.player.getBlockZ() >> 4) + Integer.parseInt(a[2]);
						Thread t = new Thread(() -> {
							try {
								var sl = server.getLevel(dim);
								for (int j = 0; j < n; j++) {
									for (int i = 0; i < n; i++) {
										int cx = pcx + i, cz = pcz + j;
										var real = server.submit(() -> {
											var ch = sl.getChunk(cx, cz);
											int h = sl.getHeight(), my = sl.getMinY();
											net.minecraft.world.level.block.state.BlockState[][] r = new net.minecraft.world.level.block.state.BlockState[256][h];
											var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
											for (int c = 0; c < 256; c++) {
												for (int y = 0; y < h; y++) {
													r[c][y] = ch.getBlockState(pos.set((cx << 4) + (c & 15), y + my, (cz << 4) + (c >> 4)));
												}
											}
											return r;
										}).join();
										result(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.chunkCompare(sl, cx, cz, real, false));
										result(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.chunkCompare(sl, cx, cz, real, true));
									}
								}
							} catch (Throwable e) {
								log("chunkcmp failed: " + e);
							} finally {
								done.set(true);
							}
						}, "eh-chunkcmp");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "calib", "spirecheck" -> {
				// calib <n>: the nether decoration's numbers over n x n chunks around the player (NetherCalib; blocking, own thread)
				int n = Integer.parseInt(a[1]);
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
						int cx0 = (mc.player.getBlockX() >> 4) - n / 2, cz0 = (mc.player.getBlockZ() >> 4) - n / 2;
						Thread t = new Thread(() -> {
							try {
								String r = "";
								for (int tries = 0; tries < 60; tries++) {
									r = a[0].equals("spirecheck") ? dev.extremehorizons.compat.bigglobe.BigGlobeCompat.spireCheck(sl, cx0, cz0, n)
										: dev.extremehorizons.compat.bigglobe.BigGlobeCompat.netherCalib(sl, cx0, cz0, n);
									if (!r.contains("not ready")) {
										break;
									}
									Thread.sleep(2000);
								}
								result(r);
							} catch (Throwable e) {
								log("calib failed: " + e);
							} finally {
								done.set(true);
							}
						}, "eh-calib");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "decorstats" -> mc -> {
				result(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.decorStats());
				return true;
			};
			case "tpair" -> mc -> {
				// tpair <x> <z> <ymin> <ymax> <yaw> <pitch>: into the middle of the tallest air run of that column (the server's
				// chunk, generated if need be) between ymin and ymax - a camera spot inside a nether cavern
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				int x = Integer.parseInt(a[1]), z = Integer.parseInt(a[2]), y0 = Integer.parseInt(a[3]), y1 = Integer.parseInt(a[4]);
				int[] best = server.submit(() -> {
					var ch = sl.getChunk(x >> 4, z >> 4);
					var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
					int bLo = -1, bHi = -2, lo = -1;
					for (int y = y0; y <= y1 + 1; y++) {
						boolean air = y <= y1 && ch.getBlockState(pos.set(x, y, z)).isAir();
						if (air && lo < 0) {
							lo = y;
						} else if (!air && lo >= 0) {
							if (y - 1 - lo > bHi - bLo) {
								bLo = lo;
								bHi = y - 1;
							}
							lo = -1;
						}
					}
					return new int[] {bLo, bHi};
				}).join();
				if (best[0] < 0) {
					log("tpair: no air at " + x + " " + z);
					return true;
				}
				int y = (best[0] + best[1]) / 2;
				serverCommand(mc, String.format(java.util.Locale.ROOT, "tp @s %d %d %d %s %s", x, y, z, a[5], a[6]));
				log("tpair " + x + " " + y + " " + z + " (air " + best[0] + ".." + best[1] + ")");
				return true;
			};
			case "bgcol" -> mc -> {
				// bgcol <x> <z> <lod>: Big Globe's segments for a column and the LOD voxels made of them
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				int bx = a[1].startsWith("~") ? mc.player.blockPosition().getX() + (a[1].length() > 1 ? Integer.parseInt(a[1].substring(1)) : 0) : Integer.parseInt(a[1]);
				int bz = a[2].startsWith("~") ? mc.player.blockPosition().getZ() + (a[2].length() > 1 ? Integer.parseInt(a[2].substring(1)) : 0) : Integer.parseInt(a[2]);
				String r = dev.extremehorizons.compat.bigglobe.BigGlobeCompat.debugColumn(sl, bx, bz, Integer.parseInt(a[3]), a.length > 4 && a[4].equals("carve"));
				log(r);
				return true;
			};
			case "cavemode" -> mc -> {
				// cavemode auto|on|off: which LOD meshes are drawn (cave meshes for a camera in a cave, caps outside)
				dev.extremehorizons.core.LodHooks.debugCaveMode = a[1].equals("deep") ? 2 : a[1].equals("on") ? 1 : a[1].equals("off") ? 0 : -1;
				log("cavemode " + a[1]);
				return true;
			};
			case "quadkinds" -> mc -> {
				// quads of every drawn slot by kind (main / cave / cap) and level
				LodManager m = LodManager.get();
				dev.extremehorizons.render.LodRenderer r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				int[] mirror = r.sectionMirror();
				var slots = m.drawSlotsForHarness();
				long[][] q = new long[3][8];
				long plantQuads = 0, plantSections = 0;
				for (int i = 0; i < slots.size(); i++) {
					int o = slots.getInt(i) * 12;
					plantQuads += mirror[o + 10];
					plantSections += mirror[o + 10] > 0 ? 1 : 0;
					long n = (mirror[o + 5] & 0xFFFF) + (mirror[o + 5] >>> 16) + (mirror[o + 6] & 0xFFFF) + (mirror[o + 6] >>> 16)
						+ (mirror[o + 7] & 0xFFFF) + (mirror[o + 7] >>> 16) + mirror[o + 8];
					int kind = Math.min(2, mirror[o + 9] & 3);
					q[kind][Math.min(7, mirror[o + 3] & 15)] += n;
				}
				StringBuilder sb = new StringBuilder("quadkinds plants " + plantQuads + " in " + plantSections + " sections, last frame " + r.lastCounters[dev.extremehorizons.render.LodRenderer.PLANT_REGION] + " plant draws;");
				String[] names = {"main", "cave", "cap"};
				for (int k = 0; k < 3; k++) {
					long t = 0;
					for (long v : q[k]) {
						t += v;
					}
					sb.append(' ').append(names[k]).append(' ').append(t).append(" (L0 ").append(q[k][0]).append(", L1 ").append(q[k][1]).append(')');
					if (k == 0) {
						sb.append(" [per level");
						for (int l = 0; l < 8; l++) {
							sb.append(' ').append(q[k][l] / 1000).append('k');
						}
						sb.append(']');
					}
				}
				result(sb.toString());
				return true;
			};
			case "gpuverify" -> mc -> {
				// every drawn slot: the GPU's section record against the CPU mirror, and the GPU's quads against the hash
				// of what was uploaded for it (stale or overwritten geometry shows up as a mismatch)
				LodManager m = LodManager.get();
				dev.extremehorizons.render.LodRenderer r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				int[] mirror = r.sectionMirror();
				int sectionBuf = r.sectionBufferForHarness();
				int arenaBuf = r.arena().buffer();
				var slots = m.drawSlotsForHarness();
				long[] hashes = m.slotHashes();
				int bad = 0, badSection = 0, checked = 0;
				StringBuilder first = new StringBuilder();
				int[] sec = new int[12];
				for (int i = 0; i < slots.size(); i++) {
					int slot = slots.getInt(i);
					int o = slot * 12;
					org.lwjgl.opengl.GL45.glGetNamedBufferSubData(sectionBuf, (long) o * 4, sec);
					boolean secOk = true;
					for (int k = 0; k < 9; k++) {
						if (k == 3) {
							continue; // coverage flags change every frame
						}
						if (sec[k] != mirror[o + k]) {
							secOk = false;
						}
					}
					if (!secOk) {
						badSection++;
					}
					int total = 0;
					total += (mirror[o + 5] & 0xFFFF) + (mirror[o + 5] >>> 16) + (mirror[o + 6] & 0xFFFF) + (mirror[o + 6] >>> 16);
					total += (mirror[o + 7] & 0xFFFF) + (mirror[o + 7] >>> 16) + mirror[o + 8] + mirror[o + 10]; // + plants (level 0)
					if (total <= 0 || hashes == null) {
						continue;
					}
					int[] q = new int[total * 2];
					org.lwjgl.opengl.GL45.glGetNamedBufferSubData(arenaBuf, (long) mirror[o + 4] * 8, q);
					checked++;
					if (LodManager.quadHash(q, 0, q.length) != hashes[slot]) {
						bad++;
						if (bad <= 4) {
							var n = m.slotOwnerOf(slot);
							first.append(" | slot ").append(slot).append(" node ").append(n == null ? "?" : "L" + n.level + " " + n.x + "," + n.z)
								.append(" quads ").append(total).append(" at ").append(mirror[o + 4]);
						}
					}
				}
				log("gpuverify drawn=" + slots.size() + " checked=" + checked + " badQuads=" + bad + " badSections=" + badSection + first);
				return true;
			};
			case "dhdepth" -> mc -> {
				// the LOD depth the shaderpack reads (dhDepthTex) as a picture: near dark, far light, cleared (1.0) red
				int tex = dev.extremehorizons.compat.iris.IrisDhPath.depthTexture();
				int w = dev.extremehorizons.compat.iris.IrisDhPath.depthWidth(), h = dev.extremehorizons.compat.iris.IrisDhPath.depthHeight();
				if (tex == 0 || w <= 0) {
					log("dhdepth: no LOD depth texture");
					return true;
				}
				java.nio.FloatBuffer fb = org.lwjgl.system.MemoryUtil.memAllocFloat(w * h);
				org.lwjgl.opengl.GL45.glGetTextureImage(tex, 0, org.lwjgl.opengl.GL11.GL_DEPTH_COMPONENT, org.lwjgl.opengl.GL11.GL_FLOAT, fb);
				float n = dev.extremehorizons.compat.iris.IrisDhPath.nearPlane(), f = dev.extremehorizons.compat.iris.IrisDhPath.farPlane();
				java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
				int cleared = 0;
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						float d = fb.get(y * w + x);
						int rgb;
						if (d >= 1f) {
							rgb = 0xC00000;
							cleared++;
						} else {
							double zn = d * 2 - 1;
							double dist = 2 * n * f / (f + n - zn * (f - n));
							int g = (int) Math.max(0, Math.min(255, Math.log(Math.max(1, dist)) / Math.log(f) * 255));
							rgb = g << 16 | g << 8 | g;
						}
						img.setRGB(x, h - 1 - y, rgb);
					}
				}
				org.lwjgl.system.MemoryUtil.memFree(fb);
				try {
					javax.imageio.ImageIO.write(img, "png", out.resolve(a[1] + ".png").toFile());
				} catch (java.io.IOException e) {
					log("dhdepth failed " + e);
				}
				log("dhdepth " + a[1] + ": " + cleared * 100 / (w * h) + "% cleared");
				return true;
			};
			case "sections" -> mc -> {
				int cx = Integer.parseInt(a[1]) >> 4, cz = Integer.parseInt(a[2]) >> 4;
				log("sections of chunk " + cx + "," + cz + ": " + dev.extremehorizons.compat.SodiumCompat.debugColumn(cx, cz)
					+ " | mask " + dev.extremehorizons.render.VanillaCoverage.debugMask(cx, cz));
				return true;
			};
			case "lodnear" -> mc -> {
				// lodnear <radius>: LOD sections drawn within that many blocks of the camera: level, kind (0 main, 1 cave,
				// 2 cap), coverage flags (1 covered, 2 partial), water quads; and the coverage mask around the camera
				int rad = a.length > 1 ? Integer.parseInt(a[1]) : 32;
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				var m = LodManager.get();
				double cx = mc.gameRenderer.getMainCamera().position().x, cy = mc.gameRenderer.getMainCamera().position().y,
					cz = mc.gameRenderer.getMainCamera().position().z;
				int[] mirror = r.sectionMirror();
				StringBuilder sb = new StringBuilder("lodnear " + rad + " around " + (int) cx + "," + (int) cy + "," + (int) cz + ":");
				int n = 0;
				for (var node : m.drawnNodes()) {
					if (node.slots == null) {
						continue;
					}
					for (int slot : node.slots) {
						int o = slot * 12;
						int ox = mirror[o], oy = mirror[o + 1], oz = mirror[o + 2], w = mirror[o + 3];
						int level = w & 15, flags = w >>> 8;
						int size = 32 << level;
						double dx = Math.max(0, Math.max(ox - cx, cx - (ox + size))), dy = Math.max(0, Math.max(oy - cy, cy - (oy + size))),
							dz = Math.max(0, Math.max(oz - cz, cz - (oz + size)));
						if (dx * dx + dy * dy + dz * dz > (double) rad * rad) {
							continue;
						}
						int water = mirror[o + 8], kind = mirror[o + 9] & 3;
						sb.append(String.format(Locale.ROOT, "%n  slot %d L%d origin %d,%d,%d kind %d flags %d water %d", slot, level, ox, oy, oz, kind, flags, water));
						if (++n > 60) {
							break;
						}
					}
				}
				int pcx = (int) Math.floor(cx) >> 4, pcz = (int) Math.floor(cz) >> 4;
				sb.append("\n  mask (z rows, x -2..2):");
				for (int dz = -2; dz <= 2; dz++) {
					sb.append("\n   ");
					for (int dx = -2; dx <= 2; dx++) {
						sb.append(String.format(Locale.ROOT, " %3d", dev.extremehorizons.render.VanillaCoverage.debugMask(pcx + dx, pcz + dz)));
					}
				}
				log(sb.toString());
				return true;
			};
			case "fog" -> mc -> {
				log("fog " + dev.extremehorizons.core.FogBridge.lastFog);
				return true;
			};
			case "column" -> mc -> {
				// column x z: the client's blocks from the surface down (what the real chunk has there)
				int x = Integer.parseInt(a[1]), z = Integer.parseInt(a[2]);
				var lvl = mc.level;
				StringBuilder sb = new StringBuilder("column " + x + "," + z + ":");
				int top = lvl.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z);
				net.minecraft.world.level.block.state.BlockState prev = null;
				int runStart = top;
				for (int y = top; y >= Math.max(lvl.getMinY(), top - 80); y--) {
					var st = lvl.getBlockState(new net.minecraft.core.BlockPos(x, y, z));
					if (prev != null && st != prev) {
						sb.append(' ').append(runStart).append("..").append(y + 1).append('=').append(prev.getBlock().getDescriptionId().replace("block.minecraft.", ""));
						runStart = y;
					}
					prev = st;
				}
				// sky light just above the first non-water block below the surface (the floor seen through the water)
				int fy = top - 1;
				while (fy > lvl.getMinY() && !lvl.getFluidState(new net.minecraft.core.BlockPos(x, fy, z)).isEmpty()) {
					fy--;
				}
				sb.append(" | sky at floor+1 (y ").append(fy + 1).append(") ").append(lvl.getBrightness(net.minecraft.world.level.LightLayer.SKY, new net.minecraft.core.BlockPos(x, fy + 1, z)))
					.append(", 8 above ").append(lvl.getBrightness(net.minecraft.world.level.LightLayer.SKY, new net.minecraft.core.BlockPos(x, fy + 9, z)))
					.append(", light section present ").append(lvl.getLightEngine().getLayerListener(net.minecraft.world.level.LightLayer.SKY)
						.getDataLayerData(net.minecraft.core.SectionPos.of(new net.minecraft.core.BlockPos(x, fy + 1, z))) != null);
				log(sb.toString());
				return true;
			};
			case "stamps" -> mc -> {
				log(LodManager.get().stampStats());
				return true;
			};
			case "lookstruct" -> {
				// lookstruct <text> <min blocks> <max blocks> [level]: turns the player to the nearest structure of a set whose
				// name contains the text, that far away, with a voxel at that level (default 3); logs where it is
				String text = a[1];
				int minB = Integer.parseInt(a[2]), maxB = Integer.parseInt(a[3]), lvl = a.length > 4 ? Integer.parseInt(a[4]) : 3;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicReference<Object[]> found = new java.util.concurrent.atomic.AtomicReference<>();
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var layer = LodManager.get() == null ? null : LodManager.get().structureLayer();
						if (layer == null) {
							log("lookstruct: no structure layer");
							return true;
						}
						int ccx = mc.player.getBlockX() >> 4, ccz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								found.set(layer.find(text, ccx, ccz, minB >> 4, maxB >> 4, lvl));
							} catch (Throwable e) {
								log("lookstruct failed: " + e);
							} finally {
								done.set(true);
							}
						}, "eh-lookstruct");
						t.setDaemon(true);
						t.start();
						return false;
					}
					if (!done.get()) {
						return false;
					}
					Object[] f = found.get();
					if (f == null) {
						result("lookstruct " + text + ": none " + minB + ".." + maxB + " blocks away");
						return true;
					}
					var m = (dev.extremehorizons.gen.structure.StructureModel) f[3];
					double tx = (m.minX + m.maxX) / 2.0 + 0.5, ty = (m.minY + m.maxY) / 2.0, tz = (m.minZ + m.maxZ) / 2.0 + 0.5;
					var eye = mc.player.getEyePosition();
					double dx = tx - eye.x, dy = ty - eye.y, dz = tz - eye.z, h = Math.sqrt(dx * dx + dz * dz);
					float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz)), pitch = (float) -Math.toDegrees(Math.atan2(dy, h));
					mc.player.setYRot(yaw);
					mc.player.setXRot(pitch);
					mc.player.yRotO = yaw;
					mc.player.xRotO = pitch;
					StringBuilder vox = new StringBuilder();
					for (int l = m.minLevel; l <= dev.extremehorizons.gen.structure.StructureModel.MAX_LEVEL; l++) {
						vox.append(" L").append(l).append('=').append(m.voxels(l));
					}
					result(String.format(Locale.ROOT, "lookstruct %s: %s at %.0f %.0f %.0f, %.0f blocks away (yaw %.1f pitch %.1f), box %dx%dx%d, voxels%s", text, m.name, tx, ty,
						tz, Math.sqrt(dx * dx + dy * dy + dz * dz), yaw, pitch, m.maxX - m.minX + 1, m.maxY - m.minY + 1, m.maxZ - m.minZ + 1, vox));
					return true;
				};
			}
			case "gotostruct" -> {
				// gotostruct <text> <min blocks> <max blocks> <level> <back> <up>: teleports to a spot <back> blocks short of the
				// nearest such structure (on the line from the player) and <up> blocks over its top, looking at its middle
				String text = a[1];
				int minB = Integer.parseInt(a[2]), maxB = Integer.parseInt(a[3]), lvl = Integer.parseInt(a[4]);
				double back = Double.parseDouble(a[5]), up = Double.parseDouble(a[6]);
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicReference<Object[]> found = new java.util.concurrent.atomic.AtomicReference<>();
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var layer = LodManager.get() == null ? null : LodManager.get().structureLayer();
						if (layer == null) {
							log("gotostruct: no structure layer");
							return true;
						}
						int ccx = mc.player.getBlockX() >> 4, ccz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								found.set(layer.find(text, ccx, ccz, minB >> 4, maxB >> 4, lvl));
							} catch (Throwable e) {
								log("gotostruct failed: " + e);
							} finally {
								done.set(true);
							}
						}, "eh-gotostruct");
						t.setDaemon(true);
						t.start();
						return false;
					}
					if (!done.get()) {
						return false;
					}
					Object[] f = found.get();
					if (f == null) {
						result("gotostruct " + text + ": none " + minB + ".." + maxB + " blocks away");
						return true;
					}
					var m = (dev.extremehorizons.gen.structure.StructureModel) f[3];
					double tx = (m.minX + m.maxX) / 2.0 + 0.5, ty = (m.minY + m.maxY) / 2.0, tz = (m.minZ + m.maxZ) / 2.0 + 0.5;
					double ox = mc.player.getX() - tx, oz = mc.player.getZ() - tz, on = Math.max(1e-3, Math.sqrt(ox * ox + oz * oz));
					double px = tx + ox / on * back, py = m.maxY + up, pz = tz + oz / on * back;
					double dx = tx - px, dy = ty - (py + 1.62), dz = tz - pz, h = Math.sqrt(dx * dx + dz * dz);
					float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz)), pitch = (float) -Math.toDegrees(Math.atan2(dy, h));
					String command = String.format(Locale.ROOT, "execute in %s run tp @s %.1f %.1f %.1f %.1f %.1f", mc.level.dimension().identifier(), px, py, pz, yaw, pitch);
					MinecraftServer server = mc.getSingleplayerServer();
					server.execute(() -> {
						ServerPlayer sp = server.getPlayerList().getPlayer(mc.player.getUUID());
						if (sp != null) {
							server.getCommands().performPrefixedCommand(sp.createCommandSourceStack(), command);
						}
					});
					StringBuilder vox = new StringBuilder();
					for (int l = m.minLevel; l <= dev.extremehorizons.gen.structure.StructureModel.MAX_LEVEL; l++) {
						vox.append(" L").append(l).append('=').append(m.voxels(l));
					}
					result(String.format(Locale.ROOT, "gotostruct %s: %s at %.0f %.0f %.0f, box %dx%dx%d y %d..%d, %d pieces, %d blocks, voxels%s | %s", text, m.name, tx, ty, tz,
						m.maxX - m.minX + 1, m.maxY - m.minY + 1, m.maxZ - m.minZ + 1, m.minY, m.maxY, m.pieces, m.blocks, vox, command));
					return true;
				};
			}
			case "seedhash" -> {
				// seedhash <x> <z> <n> <max level> [rounds]: n x n nodes per level around a block position, built straight from
				// the seed with the per-column caches off and on (each time by a new thread: a fresh sampler); a hash of every
				// voxel per level and the time per node. The same hashes = the same terrain
				int cx = Integer.parseInt(a[1]), cz = Integer.parseInt(a[2]), n = Integer.parseInt(a[3]), maxLevel = Integer.parseInt(a[4]);
				int rounds = a.length > 5 ? Integer.parseInt(a[5]) : 2;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
						if (ctx == null) {
							log("seedhash: no seed generation");
							return true;
						}
						Thread outer = new Thread(() -> {
							try {
								long[][] hash = new long[2][maxLevel + 1];
								double[][] ms = new double[2][maxLevel + 1];
								long[][] evals = new long[2][maxLevel + 1];
								// night 2: both modes without the shared surface cache (one mode's searches answered the other's:
								// the same hashes whatever the change, and its time) - "surface" mode switches it itself
								boolean noSurf = dev.extremehorizons.gen.SeedContext.debugNoSurfaceCache;
								dev.extremehorizons.gen.SeedContext.debugNoSurfaceCache = true;
								for (int round = 0; round < rounds; round++) {
									for (int mode = 0; mode < 2; mode++) {
										final int fm = mode;
										if (a.length > 6 && a[6].equals("lean")) {
											// both with everything else on: the wrapped game functions (0) / the lean rebuild (1): the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.leanNodes(mode == 1);
										} else if (a.length > 6 && a[6].equals("noise")) {
											// both with everything else on: the game's noise (0) / FastNoise (1): the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.fastNoise(mode == 1);
										} else if (a.length > 6 && a[6].equals("spline")) {
											// night 2: splines through the game's CubicSpline (0) / SplineNode (1): the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.splinePort(mode == 1);
										} else if (a.length > 6 && a[6].equals("spec")) {
											// night 2: density trees as they are (0) / a class per position (1): the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.specialize(mode == 1);
										} else if (a.length > 6 && a[6].equals("sign")) {
											// night 2: full density probes (0) / sign-only (1): the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.signShortcutOn = mode == 1;
										} else if (a.length > 6 && a[6].equals("climb")) {
											// night 2: the surface search re-probing (0) / skipping (1) the climb's last solid height
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.debugNoClimbSkip = mode == 0;
										} else if (a.length > 6 && a[6].equals("adapt")) {
											// night 2: noise memos always on (0) / pausing where they answer nothing (1)
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.noiseMemoAdaptive(mode == 1);
										} else if (a.length > 6 && a[6].equals("memo")) {
											// night 2: without (0) / with (1) the per-sampler noise memos: the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.noiseMemo(mode == 1);
										} else if (a.length > 6 && a[6].equals("blended")) {
											// night 2: BlendedNoise vanilla (0) / FastNoise.Blended (1): the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.fastBlended(mode == 1);
										} else if (a.length > 6 && a[6].equals("end")) {
											// night 2: the End's island function vanilla (0) / FastEndIslands (1): the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.fastEnd(mode == 1);
										} else if (a.length > 6 && a[6].equals("surface")) {
											// night 2: surface searches without (0) / with (1) the shared result cache: the same voxels expected
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.debugNoSurfaceCache = mode == 0;
										} else if (a.length > 6 && a[6].equals("quart")) {
											// both with the column caches: flat caches read per block (0) / per quart (1) - different voxels, the time
											dev.extremehorizons.gen.SeedContext.autoColumns(true);
											dev.extremehorizons.gen.SeedContext.quartFlat(mode == 1);
										} else {
											dev.extremehorizons.gen.SeedContext.autoColumns(mode == 1);
										}
										Thread t = new Thread(() -> {
											dev.extremehorizons.data.NodeVolume vol = new dev.extremehorizons.data.NodeVolume();
											var sampler = ctx.sampler();
											for (int level = 0; level <= maxLevel; level++) {
												int shift = dev.extremehorizons.data.Levels.sectionBlockShift(level);
												int nx0 = (cx >> shift) - n / 2, nz0 = (cz >> shift) - n / 2;
												long h = 1125899906842597L;
												long e0 = sampler.densityEvals;
												long t0 = System.nanoTime();
												for (int j = 0; j < n; j++) {
													for (int i = 0; i < n; i++) {
														dev.extremehorizons.gen.SeedNodeGenerator.generate(ctx, level, nx0 + i, nz0 + j, vol);
														int len = vol.heightVoxels * dev.extremehorizons.data.NodeVolume.PLANE;
														int[] d = vol.data;
														for (int k = 0; k < len; k++) {
															h = 31 * h + d[k];
														}
													}
												}
												ms[fm][level] = (System.nanoTime() - t0) / 1e6 / (n * n);
												hash[fm][level] = h;
												evals[fm][level] = (sampler.densityEvals - e0) / (n * n);
											}
										}, "eh-seedhash-" + mode);
										t.start();
										t.join();
									}
								}
								dev.extremehorizons.gen.SeedContext.autoColumns(true);
								dev.extremehorizons.gen.SeedContext.debugNoSurfaceCache = noSurf;
								dev.extremehorizons.gen.SeedContext.fastEnd(true);
								dev.extremehorizons.gen.SeedContext.fastBlended(true);
								dev.extremehorizons.gen.SeedContext.noiseMemo(true);
								dev.extremehorizons.gen.SeedContext.noiseMemoAdaptive(true);
								dev.extremehorizons.gen.SeedContext.debugNoClimbSkip = false;
								dev.extremehorizons.gen.SeedContext.signShortcutOn = true;
								dev.extremehorizons.gen.SeedContext.specialize(true);
								dev.extremehorizons.gen.SeedContext.splinePort(true);
								log("seedhash: " + ctx.specializedClasses() + " per-position classes in " + ctx.dimension);
								dev.extremehorizons.gen.SeedContext.quartFlat(true);
								dev.extremehorizons.gen.SeedContext.leanNodes(true);
								dev.extremehorizons.gen.SeedContext.fastNoise(true);
								StringBuilder sb = new StringBuilder("seedhash at " + cx + " " + cz + ", " + n + "x" + n + " nodes per level (last of " + rounds + " rounds): level: off ms, on ms, speedup, same voxels");
								boolean all = true;
								double sumOff = 0, sumOn = 0;
								for (int level = 0; level <= maxLevel; level++) {
									boolean same = hash[0][level] == hash[1][level];
									all &= same;
									sumOff += ms[0][level];
									sumOn += ms[1][level];
									sb.append(String.format(Locale.ROOT, "%n  L%d: %.1f ms, %.1f ms, %.2fx, %s (%d / %d density probes a node)", level, ms[0][level], ms[1][level],
										ms[0][level] / Math.max(1e-9, ms[1][level]), same ? "same" : "DIFFERENT", evals[0][level], evals[1][level]));
								}
								sb.append(String.format(Locale.ROOT, "%n  all levels: %.1f -> %.1f ms (%.2fx), %s", sumOff, sumOn, sumOff / Math.max(1e-9, sumOn), all ? "ALL THE SAME" : "DIFFERENCES"));
								result(sb.toString());
							} catch (Throwable e) {
								log("seedhash failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-seedhash");
						outer.setDaemon(true);
						outer.start();
					}
					return done.get();
				};
			}
			case "pregenstat" -> mc -> {
				// the band's generation, the CPU budget, and where the server keeps chunks: loaded, waiting to unload, saves
				// waiting for the IO thread (their NBT), saves packed and not yet written; the heap
				String io = "";
				try {
					var server = mc.getSingleplayerServer();
					var sl = server.getLevel(mc.level.dimension());
					var cm = sl.getChunkSource().chunkMap;
					java.lang.reflect.Field wf = net.minecraft.world.level.chunk.storage.SimpleRegionStorage.class.getDeclaredField("worker");
					wf.setAccessible(true);
					Object worker = wf.get(cm);
					java.lang.reflect.Field pf = net.minecraft.world.level.chunk.storage.IOWorker.class.getDeclaredField("pendingWrites");
					pf.setAccessible(true);
					int pending = ((java.util.Map<?, ?>) pf.get(worker)).size();
					java.lang.reflect.Field uf = net.minecraft.server.level.ChunkMap.class.getDeclaredField("pendingUnloads");
					uf.setAccessible(true);
					int unloads = ((java.util.Map<?, ?>) uf.get(cm)).size();
					java.lang.reflect.Field af = net.minecraft.server.level.ChunkMap.class.getDeclaredField("activeChunkWrites");
					af.setAccessible(true);
					int active = ((java.util.concurrent.atomic.AtomicInteger) af.get(cm)).get();
					Runtime rt = Runtime.getRuntime();
					io = " | chunks loaded " + cm.size() + ", unloading " + unloads + ", saves being encoded " + active + ", saves waiting for the io thread " + pending
						+ ", packed " + dev.extremehorizons.core.ChunkPrecompress.pending() + " | heap " + ((rt.totalMemory() - rt.freeMemory()) >> 20) + " of " + (rt.totalMemory() >> 20)
						+ " MiB";
				} catch (Throwable t) {
					io = " | io: " + t;
				}
				result("pregenstat " + (a.length > 1 ? a[1] : "") + ": " + dev.extremehorizons.world.PregenBand.stats() + " | cpu " + dev.extremehorizons.core.CpuBudget.stats()
					+ " | lod queued " + (LodManager.get() == null ? 0 : LodManager.get().queuedNodes()) + io
					+ (LodManager.get() != null && LodManager.get().seedContext() != null ? String.format(Locale.ROOT, " | samplers %d, %.0f ms each",
						LodManager.get().seedContext().samplersMade.sum(), LodManager.get().seedContext().samplerNanos.sum() / 1e6 / Math.max(1, LodManager.get().seedContext().samplersMade.sum())) : ""));
				return true;
			};
			case "overlayverify" -> mc -> {
				// overlayverify on | off | report: every real-chunk overlay made with and without the sky rows, compared
				if (a[1].equals("report")) {
					result("overlayverify: " + dev.extremehorizons.ingest.RealOverlay.VERIFIED.get() + " overlays made both ways, "
						+ dev.extremehorizons.ingest.RealOverlay.MISMATCHED.get() + " differ, " + dev.extremehorizons.ingest.RealOverlay.SKIPPED.get()
						+ " left out (chunks kept arriving under them)"
						+ (dev.extremehorizons.ingest.RealOverlay.MISMATCHED.get() == 0 ? " (ALL THE SAME)" : " (DIFFERENT)"));
				} else {
					dev.extremehorizons.ingest.RealOverlay.verify = a[1].equals("on");
				}
				return true;
			};
			case "seedreal" -> {
				// seedreal [radius] [step]: the seed sampler's island columns against the real chunks around the player, with
				// the island search of before R89 and of now (the server makes the chunks: on a copy of a save only)
				int radius = a.length > 1 ? Integer.parseInt(a[1]) : 256, step = a.length > 2 ? Integer.parseInt(a[2]) : 4;
				if (a.length > 3) {
					dev.extremehorizons.gen.SeedContext.islandBottomStep = Integer.parseInt(a[3]); // [underside step]
				}
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
						int px = mc.player.getBlockX(), pz = mc.player.getBlockZ();
						Thread t = new Thread(() -> {
							try {
								result(ColumnCheck.seedReal(sl, px, pz, radius, step));
							} catch (Throwable e) {
								log("seedreal failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-seedreal");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "shadegrid" -> mc -> {
				dev.extremehorizons.gen.SeedNodeGenerator.shadeGrid = Integer.parseInt(a[1]);
				return true;
			};
			case "waitflash" -> {
				// waitflash [intensity] [timeout s]: until the End's sky flash is at least that strong (and still rising or at its
				// peak: the next frames are lit by it)
				float want = a.length > 1 ? Float.parseFloat(a[1]) : 0.9f;
				double timeout = a.length > 2 ? Double.parseDouble(a[2]) : 45;
				long[] t0 = {0};
				yield mc -> {
					if (t0[0] == 0) {
						t0[0] = System.nanoTime();
					}
					var f = mc.level == null ? null : mc.level.endFlashState();
					float now = f == null ? 0f : f.getIntensity(1f);
					if (now >= want || f == null || (System.nanoTime() - t0[0]) / 1e9 > timeout) {
						log(String.format(Locale.ROOT, "waitflash: intensity %.2f after %.1f s", now, (System.nanoTime() - t0[0]) / 1e9));
						return true;
					}
					return false;
				};
			}
			case "covfix" -> mc -> {
				// covfix on|off: off = the pre-R129 coverage flags (a node rebuilt since the draw list drawn unmasked)
				dev.extremehorizons.render.VanillaCoverage.debugOldSlots = a[1].equals("off");
				return true;
			};
			case "ytop" -> mc -> {
				// ytop on|off: floating islands' LODs flattened to the islands' ceiling (R135) or as tall as their voxels
				dev.extremehorizons.world.LodManager.debugNoYTop = a[1].equals("off");
				return true;
			};
			case "pointislands" -> mc -> {
				// pointislands on|off: floating islands sampled at each coarse voxel's middle only, as before R135 (relod after)
				dev.extremehorizons.gen.SeedNodeGenerator.debugPointIslands = a[1].equals("on");
				return true;
			};
			case "relod" -> mc -> {
				// relod: every LOD of this dimension made again (with saveLods=false: nothing is read back from the save)
				LodManager.onLevelChange(mc.level);
				log("relod");
				return true;
			};
			case "tpstruct" -> {
				// tpstruct <text> <min blocks> <max blocks> <back> <up> [pitch] [yaw side]: to the nearest structure of the
				// structure layer whose set's name contains text - <back> blocks south of its middle, <up> over its lowest
				// block, looking north at it
				String text = a[1];
				int minB = Integer.parseInt(a[2]), maxB = Integer.parseInt(a[3]), back = Integer.parseInt(a[4]), up = Integer.parseInt(a[5]);
				float pitch = a.length > 6 ? Float.parseFloat(a[6]) : 30f;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				String[] cmd = {null};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var layer = LodManager.get() == null ? null : LodManager.get().structureLayer();
						if (layer == null) {
							log("tpstruct: no structure layer");
							return true;
						}
						int ccx = mc.player.getBlockX() >> 4, ccz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								Object[] f = ColumnCheck.findNamed(layer, text, a.length > 7 ? a[7] : null, ccx, ccz, minB >> 4, maxB >> 4);
								if (f == null) {
									result("tpstruct " + text + ": none found");
									return;
								}
								var m = (dev.extremehorizons.gen.structure.StructureModel) f[3];
								int x = (m.minX + m.maxX) / 2, z = (m.minZ + m.maxZ) / 2;
								cmd[0] = String.format(Locale.ROOT, "tp @s %d %d %d 180 %.1f", x, m.minY + up, z + back, pitch);
								result(String.format(Locale.ROOT, "tpstruct %s at %d %d, y %d..%d, %d pieces (%d shape the ground)", m.name, x, z, m.minY, m.maxY, m.pieces,
									m.pads.length / 6));
							} catch (Throwable e) {
								log("tpstruct failed: " + e);
							} finally {
								done.set(true);
							}
						}, "eh-tpstruct");
						t.setDaemon(true);
						t.start();
					}
					if (!done.get()) {
						return false;
					}
					if (cmd[0] != null) {
						serverCommand(mc, cmd[0]);
					}
					return true;
				};
			}
			case "shadecheck" -> {
				// shadecheck [nodes]: the light under the islands in seed LODs (by thickness / by edge distance) against the real
				// chunks around the player (the server makes them: on a copy of a save only)
				int nodes = a.length > 1 ? Integer.parseInt(a[1]) : 2;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
						int px = mc.player.getBlockX(), pz = mc.player.getBlockZ();
						Thread t = new Thread(() -> {
							try {
								result(ColumnCheck.shadeCheck(sl, px, pz, nodes));
							} catch (Throwable e) {
								log("shadecheck failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-shadecheck");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "beardcheck" -> {
				// beardcheck <text> <min blocks> <max blocks>: the nearest such structure and the ground under it as the level 0
				// LOD predicts them against the world's own chunks (the server makes them: on a copy of a save only)
				String text = a[1];
				int minB = Integer.parseInt(a[2]), maxB = Integer.parseInt(a[3]);
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var lm = LodManager.get();
						var server = mc.getSingleplayerServer();
						if (lm == null || server == null) {
							log("beardcheck: no LOD world");
							return true;
						}
						var sl = server.getLevel(mc.level.dimension());
						int ccx = mc.player.getBlockX() >> 4, ccz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								result(ColumnCheck.beardCheck(lm, sl, text, a.length > 4 ? a[4] : null, ccx, ccz, minB >> 4, maxB >> 4));
							} catch (Throwable e) {
								log("beardcheck failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-beardcheck");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "emptycover" -> mc -> {
				// emptycover on|off: empty real sections hide the LOD (R96) / as before
				dev.extremehorizons.compat.SodiumCompat.debugNoEmptyCover = a[1].equals("off");
				return true;
			};
			case "islandlight" -> mc -> {
				// islandlight old|new: the air under seed islands lit by the rock's thickness (R89) / by the edge distance (R95)
				dev.extremehorizons.gen.SeedNodeGenerator.debugOldIslandLight = a[1].equals("old");
				return true;
			};
			case "eavefill" -> mc -> {
				// eavefill old|new: the ground under structures raised to each column's lowest block (before R94) / to the ground level
				dev.extremehorizons.gen.structure.StructureModel.FILL_TO_LOWEST = a[1].equals("old");
				return true;
			};
			case "exactreal" -> {
				// exactreal [tiles] [spread in tiles] [old]: exact tiles against the same chunks really generated (the server
				// makes them: on a copy of a save only); old = whole-height tiles stored as before R89
				int n = a.length > 1 ? Integer.parseInt(a[1]) : 2, spread = a.length > 2 ? Integer.parseInt(a[2]) : 6;
				boolean old = a.length > 3 && a[3].equals("old");
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							dev.extremehorizons.ingest.ChunkIngestor.debugPartialTiles = old;
							try {
								result(ColumnCheck.exactReal(sl, pcx, pcz, n, spread));
							} catch (Throwable e) {
								log("exactreal failed: " + e);
								e.printStackTrace();
							} finally {
								dev.extremehorizons.ingest.ChunkIngestor.debugPartialTiles = false;
								done.set(true);
							}
						}, "eh-exactreal");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "exactcmp" -> {
				// exactcmp [tiles] [spread in tiles]: whole exact tiles with the noise column caches (and the tile's biome cache)
				// off, on and off again
				int n = a.length > 1 ? Integer.parseInt(a[1]) : 4, spread = a.length > 2 ? Integer.parseInt(a[2]) : 40;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								result(ColumnCheck.exact(sl, pcx, pcz, n, spread));
							} catch (Throwable e) {
								log("exactcmp failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-exactcmp");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "colcheck" -> {
				// colcheck [chunks] [spread]: the game's biome and noise steps with the per-column caches off and on, for
				// chunks scattered over [spread] chunks around the player: every block and biome must be the same
				int n = a.length > 1 ? Integer.parseInt(a[1]) : 32, spread = a.length > 2 ? Integer.parseInt(a[2]) : 64;
				if (a.length > 3 && a[3].equals("explain")) {
					dev.extremehorizons.gen.NoiseColumns.explain = true;
					dev.extremehorizons.gen.NoiseColumns.reset();
				}
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								result(ColumnCheck.run(sl, pcx, pcz, n, spread, a.length > 3 && !a[3].equals("explain") ? a[3].equals("on") ? 1 : 0 : -1));
							} catch (Throwable e) {
								log("colcheck failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-colcheck");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "noisecheck" -> {
				// noisecheck [samples per noise]: FastNoise against the game's noise, bit for bit, and the time of each
				int n = a.length > 1 ? Integer.parseInt(a[1]) : 20000;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
						if (ctx == null) {
							log("noisecheck: no seed generation");
							return true;
						}
						Thread t = new Thread(() -> {
							try {
								result("noisecheck: " + ctx.sampler().noiseCheck(n));
							} catch (Throwable e) {
								log("noisecheck failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-noisecheck");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "dfdump" -> mc -> {
				// dfdump [depth]: the y-dependent skeleton of the seed sampler's density trees -> dfdump.txt
				var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
				if (ctx != null) {
					dump("dfdump.txt", ctx.sampler().describe(a.length > 1 ? Integer.parseInt(a[1]) : 40));
					log("dfdump written");
				}
				return true;
			};
			case "buildphases" -> mc -> {
				// buildphases [reset]: where node build time went since the last reset (totals in ms over all threads, and shares)
				if (a.length > 1 && a[1].equals("reset")) {
					dev.extremehorizons.core.BuildPhases.reset();
				} else {
					result("buildphases (ms in all, share):" + dev.extremehorizons.core.BuildPhases.report(1));
				}
				return true;
			};
			case "meshstats" -> mc -> {
				// meshstats on | off | report: what the opaque faces meshed since "on" would need as quads if faces
				// differing in light / biome / material could share one
				if (a[1].equals("report")) {
					var st = dev.extremehorizons.mesh.GreedyMesher.STATS;
					StringBuilder sb = new StringBuilder("meshstats (opaque faces): level: cells | quads as made | same surface (light ignored) | same material (light, biome ignored) | shape alone");
					long[] sum = new long[6];
					for (int l = 0; l < 16; l++) {
						if (st.get(l * 6) == 0) {
							continue;
						}
						for (int i = 0; i < 6; i++) {
							sum[i] += st.get(l * 6 + i);
						}
						sb.append(String.format(Locale.ROOT, "%n  L%d: %d | %d | %d (%.2fx) | %d (%.2fx) | %d (%.2fx) | %d slices", l, st.get(l * 6), st.get(l * 6 + 1), st.get(l * 6 + 4),
							(double) st.get(l * 6 + 1) / Math.max(1, st.get(l * 6 + 4)), st.get(l * 6 + 2), (double) st.get(l * 6 + 1) / Math.max(1, st.get(l * 6 + 2)), st.get(l * 6 + 3),
							(double) st.get(l * 6 + 1) / Math.max(1, st.get(l * 6 + 3)), st.get(l * 6 + 5)));
					}
					sb.append(String.format(Locale.ROOT, "%n  all: %d | %d | %d (%.2fx) | %d (%.2fx) | %d (%.2fx)", sum[0], sum[1], sum[4], (double) sum[1] / Math.max(1, sum[4]), sum[2],
						(double) sum[1] / Math.max(1, sum[2]), sum[3], (double) sum[1] / Math.max(1, sum[3])));
					result(sb.toString());
				} else {
					dev.extremehorizons.mesh.GreedyMesher.debugStats = a[1].equals("on");
					for (int i = 0; i < 96; i++) {
						dev.extremehorizons.mesh.GreedyMesher.STATS.set(i, 0);
					}
				}
				return true;
			};
			case "waterstats" -> {
				int[] lv = java.util.Arrays.stream(a[1].split(",")).mapToInt(Integer::parseInt).toArray();
				int r = Integer.parseInt(a[2]);
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				boolean[] started = {false};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						double px = mc.player.getX(), pz = mc.player.getZ();
						Thread t = new Thread(() -> {
							try {
								result(MergeCheck.waterStats(lv, r, px, pz));
							} catch (Throwable e) {
								log("waterstats failed: " + e);
							} finally {
								done.set(true);
							}
						}, "eh-waterstats");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "mergecheck" -> {
				// mergecheck <levels a,b,c> <radius nodes>: meshes with merged biome tints (R128) drawn the same as before?
				int[] lv = java.util.Arrays.stream(a[1].split(",")).mapToInt(Integer::parseInt).toArray();
				int r = Integer.parseInt(a[2]);
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				boolean[] started = {false};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						double px = mc.player.getX(), pz = mc.player.getZ();
						Thread t = new Thread(() -> {
							try {
								result(MergeCheck.run(lv, r, px, pz));
							} catch (Throwable e) {
								log("mergecheck failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-mergecheck");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "qstats" -> mc -> {
				// qstats on | qstats read <label>: what a per-quad cull would leave out of the drawn quads (summed over frames)
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				if (a[1].equals("on")) {
					if (r != null) {
						r.takeQuadStats();
					}
					dev.extremehorizons.render.LodRenderer.debugQuadStats = true;
				} else if (r != null) {
					dev.extremehorizons.render.LodRenderer.debugQuadStats = false;
					int[] q = r.takeQuadStats();
					double n = Math.max(1, Integer.toUnsignedLong(q[0]));
					result(String.format(java.util.Locale.ROOT, "qstats %s: %d quads (%d commands): outside the frustum %.1f%%, facing away %.1f%%, hidden %.1f%%, any %.1f%%",
						a.length > 2 ? a[2] : "", Integer.toUnsignedLong(q[0]), q[5], 100 * Integer.toUnsignedLong(q[1]) / n, 100 * Integer.toUnsignedLong(q[2]) / n,
						100 * Integer.toUnsignedLong(q[3]) / n, 100 * Integer.toUnsignedLong(q[4]) / n));
				}
				return true;
			};
			case "secondafter" -> mc -> {
				// secondafter on|off (night 2): the second cull pass's quads in a draw of their own after the colour pass (on) or
				// in the pre-pass + colour pass (off, default)
				dev.extremehorizons.compat.iris.IrisDhPath.debugSecondAfter = a[1].equals("on");
				return true;
			};
			case "recull" -> mc -> {
				// recull on|off|read <label> (night 2): the kept quads re-culled after a full depth pre-pass (LodRenderer.quadCullSecond(true))
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				if (a[1].equals("read")) {
					if (r != null) {
						result(String.format(java.util.Locale.ROOT, "recull %s: %d frames, %.0f quads a frame out of the colour pass (with cullstats)", a.length > 2 ? a[2] : "",
							r.statFrames, r.statRecull / Math.max(1.0, r.statFrames)));
						r.statRecull = r.statFrames = 0;
					}
				} else {
					dev.extremehorizons.render.LodRenderer.debugNoRecull = a[1].equals("off");
				}
				return true;
			};
			case "keptstat" -> mc -> {
				// keptstat on|off|read <label> (night 2): of the quads the first cull pass keeps, how many this frame's own
				// pyramid hides (exact test, second pass): what culling them again before the colour pass could save
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				if (a[1].equals("read")) {
					if (r != null) {
						result(String.format(java.util.Locale.ROOT, "keptstat %s: %d frames, kept %.0f quads a frame, %.0f of them hidden in this frame's pyramid (%.1f%%)",
							a.length > 2 ? a[2] : "", r.statFrames, r.statKept / Math.max(1.0, r.statFrames), r.statKeptHidden / Math.max(1.0, r.statFrames),
							100.0 * r.statKeptHidden / Math.max(1, r.statKept)));
						r.statKept = r.statKeptHidden = r.statFrames = 0;
					}
				} else {
					dev.extremehorizons.render.LodRenderer.debugKeptStat = a[1].equals("on");
					if (r != null) {
						r.statKept = r.statKeptHidden = r.statFrames = 0;
					}
				}
				return true;
			};
			case "qpass" -> mc -> {
				// qpass reset | qpass read <label>: per-quad cull per frame - left out by last frame's pyramid, back in sight in
				// this frame's (drawn by the second pass)
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				if (r != null) {
					if (a[1].equals("read")) {
						double fr = Math.max(1, r.statFrames);
						result(String.format(java.util.Locale.ROOT, "qpass %s: %d frames (%d second passes), left out %.0f quads a frame, back in sight %.1f a frame (%.4f%%), second draw overflow %d quads, list full %d frames",
							a.length > 2 ? a[2] : "", r.statFrames, r.secondRuns, r.statCulled / fr, r.statBack / fr, r.statCulled == 0 ? 0 : 100.0 * r.statBack / r.statCulled,
							r.statOverflow, r.statListFull));
					}
					r.statCulled = 0;
					r.statBack = 0;
					r.statFrames = 0;
					r.secondRuns = 0;
					r.statOverflow = 0;
					r.statListFull = 0;
				}
				return true;
			};
			case "qdilate" -> mc -> {
				// qdilate <px> | auto: the per-quad cull's footprint margin
				dev.extremehorizons.render.LodRenderer.debugQuadDilate = a[1].equals("auto") ? -1f : Float.parseFloat(a[1]);
				dev.extremehorizons.render.LodRenderer.debugQuadDilate1 = a.length > 2 ? Float.parseFloat(a[2]) : -1f;
				return true;
			};
			case "qbias" -> mc -> {
				// qbias <rel> <vox> <blocks> [<rel> <vox> <blocks> of the first pass] | default: the per-quad cull's depth margin
				if (a[1].equals("default")) {
					dev.extremehorizons.render.LodRenderer.debugQuadBias2 = null;
					dev.extremehorizons.render.LodRenderer.debugQuadBias1 = null;
					return true;
				}
				float[] b2 = {Float.parseFloat(a[1]), Float.parseFloat(a[2]), Float.parseFloat(a[3])};
				dev.extremehorizons.render.LodRenderer.debugQuadBias2 = b2;
				dev.extremehorizons.render.LodRenderer.debugQuadBias1 = a.length > 6
					? new float[] {Float.parseFloat(a[4]), Float.parseFloat(a[5]), Float.parseFloat(a[6])} : b2;
				return true;
			};
			case "jitter" -> mc -> {
				// jitter on | nosmall | noexact | off | noprobe: the per-quad cull's use of this frame's sample positions;
				// jitter read: the last probe
				if (a[1].equals("read")) {
					var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
					result(r == null ? "probe: no renderer" : r.probeReport());
					return true;
				}
				dev.extremehorizons.render.LodRenderer.debugNoProbe = a[1].equals("noprobe");
				dev.extremehorizons.render.LodRenderer.debugJitterOff = switch (a[1]) {
					case "nosmall" -> 1;
					case "noexact" -> 2;
					case "off", "noprobe" -> 3;
					default -> 0;
				};
				return true;
			};
			case "covwatch" -> mc -> {
				// covwatch on | read <label>: columns whose coverage drops from one frame to the next (the LOD back over real
				// terrain / water)
				if (a[1].equals("on")) {
					dev.extremehorizons.render.VanillaCoverage.watchDrops = 0;
					dev.extremehorizons.render.VanillaCoverage.watchWaterDrops = 0;
					dev.extremehorizons.render.VanillaCoverage.watchFrames = 0;
					dev.extremehorizons.render.VanillaCoverage.watchStale = 0;
					dev.extremehorizons.render.VanillaCoverage.watchStaleFrames = 0;
					dev.extremehorizons.render.VanillaCoverage.watchLog.clear();
					dev.extremehorizons.render.VanillaCoverage.debugWatch = true;
				} else {
					result("covwatch " + (a.length > 2 ? a[2] : "") + ": " + dev.extremehorizons.render.VanillaCoverage.watchFrames + " frames, "
						+ dev.extremehorizons.render.VanillaCoverage.watchDrops + " column drops (" + dev.extremehorizons.render.VanillaCoverage.watchWaterDrops
						+ " with water); drawn nodes over real chunks rebuilt since the draw list: " + dev.extremehorizons.render.VanillaCoverage.watchStale
						+ " in " + dev.extremehorizons.render.VanillaCoverage.watchStaleFrames + " frames");
					dev.extremehorizons.render.VanillaCoverage.debugWatch = false;
				}
				return true;
			};
			case "staticskip" -> mc -> {
				// staticskip on|off: the second pass skipped on an unchanged pyramid from an unchanged camera (plain path)
				dev.extremehorizons.render.LodRenderer.debugNoStaticSkip = a[1].equals("off");
				return true;
			};
			case "surfcache" -> mc -> {
				// surfcache on|off|read <label>: the seed sampler's shared surface result cache (SeedContext)
				var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
				if (a[1].equals("read")) {
					if (ctx != null) {
						long h = ctx.surfaceHits(), m = ctx.surfaceMisses();
						result(String.format(Locale.ROOT, "surfcache %s: %d hits, %d searched (%.1f%% answered from the cache)", a.length > 2 ? a[2] : "", h, m,
							100.0 * h / Math.max(1, h + m)));
					}
				} else if (a[1].equals("clear")) {
					// (R152f: emptied - A/B over the same ground)
					if (ctx != null) {
						ctx.clearSurfaceCache();
					}
				} else {
					dev.extremehorizons.gen.SeedContext.debugNoSurfaceCache = a[1].equals("off");
				}
				return true;
			};
			case "progbin" -> mc -> {
				// progbin: the cull programs' driver binaries into the results (NVIDIA: the assembly is readable in them)
				var r = dev.extremehorizons.render.LodRenderer.getIfCreated();
				if (r != null) {
					for (var e : r.cullBinaries().entrySet()) {
						try {
							java.nio.file.Files.write(outDirOrNull().resolve("prog-" + e.getKey() + ".bin"), e.getValue());
						} catch (java.io.IOException ex) {
							log("progbin: " + ex);
						}
					}
				}
				return true;
			};
			case "qvariant" -> mc -> {
				// qvariant split|one: the first cull pass as two dispatches (opaque-only variant + full for water) or one
				dev.extremehorizons.render.LodRenderer.debugOneQcull = a[1].equals("one");
				return true;
			};
			case "flatcount" -> mc -> {
				// flatcount <columns a side> <spacing> <precision>: surface searches (no shared cache) on a fresh sampler,
				// counting FastNoise samples: all, at y = 0, and distinct y = 0 ones (noise, x, z) - repeats = work cached nowhere
				var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
				if (ctx == null) {
					return true;
				}
				int side = Integer.parseInt(a[1]), sp = Integer.parseInt(a[2]), prec = Integer.parseInt(a[3]);
				int px = mc.player.blockPosition().getX() + 50000, pz = mc.player.blockPosition().getZ();
				Thread t = new Thread(() -> {
					var s = ctx.sampler();
					dev.extremehorizons.gen.SeedContext.debugNoSurfaceCache = true;
					dev.extremehorizons.gen.FastNoise.countCalls = dev.extremehorizons.gen.FastNoise.countFlat = 0;
					dev.extremehorizons.gen.FastNoise.countKeys.clear();
					dev.extremehorizons.gen.FastNoise.countThread = Thread.currentThread();
					dev.extremehorizons.gen.FastNoise.counting = true;
					for (int j = 0; j < side; j++) {
						for (int i = 0; i < side; i++) {
							s.surface(px + i * sp, pz + j * sp, prec);
						}
					}
					dev.extremehorizons.gen.FastNoise.counting = false;
					dev.extremehorizons.gen.FastNoise.countThread = null;
					dev.extremehorizons.gen.SeedContext.debugNoSurfaceCache = false;
					double n = side * side;
					result(String.format(Locale.ROOT, "flatcount %d columns %d apart, precision %d: %.1f samples a column, %.1f at y 0, %.1f distinct at y 0", side * side, sp, prec,
						dev.extremehorizons.gen.FastNoise.countCalls / n, dev.extremehorizons.gen.FastNoise.countFlat / n, dev.extremehorizons.gen.FastNoise.countKeys.size() / n));
				});
				t.start();
				try {
					t.join();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return true;
			};
			case "signstat" -> mc -> {
				// signstat on|off|read <label>: could the surface probes be decided by part of the terrain root (SeedContext.signStat)
				var S = dev.extremehorizons.gen.SeedContext.SIGN;
				if (a[1].equals("read")) {
					long n = Math.max(1, S[0].sum());
					result(String.format(Locale.ROOT, "signstat %s: %d probes, %.1f%% air; decided by s %.1f%% (%d misses), by min(s,t) %.1f%% (%d misses); s %.0f ns, t %.0f ns, n %.0f ns a probe; n over its max %d%s",
						a.length > 2 ? a[2] : "", S[0].sum(), 100.0 * S[1].sum() / n, 100.0 * S[2].sum() / n, S[4].sum(), 100.0 * S[3].sum() / n, S[5].sum(),
						S[6].sum() / (double) n, S[7].sum() / (double) n, S[8].sum() / (double) n, S[9].sum(),
						dev.extremehorizons.gen.SeedContext.signShape == null ? "" : " | root not ADD(MIN): " + dev.extremehorizons.gen.SeedContext.signShape));
					for (var x : S) {
						x.reset();
					}
				} else {
					dev.extremehorizons.gen.SeedContext.debugSignStat = a[1].equals("on");
				}
				return true;
			};
			case "fastgen" -> mc -> {
				// fastgen memo|blended|end on|off: night 2's bit-exact noise ports for samplers made afterwards (nodebench threads)
				boolean on = a[2].equals("on");
				if (a[1].equals("vmemo") && a[2].equals("read")) {
					result(String.format(Locale.ROOT, "vmemo: %d 2D samples through memos, %.1f%% answered", dev.extremehorizons.gen.FastNoise.FlatMemo.statCalls,
						100.0 * dev.extremehorizons.gen.FastNoise.FlatMemo.statHits / Math.max(1, dev.extremehorizons.gen.FastNoise.FlatMemo.statCalls)));
				} else if (a[1].equals("vmemo")) {
					dev.extremehorizons.gen.FastNoise.vanillaMemoOn = on;
				} else if (a[1].equals("spec")) {
					dev.extremehorizons.gen.SeedContext.specialize(on);
				} else if (a[1].equals("memoadapt")) {
					dev.extremehorizons.gen.SeedContext.noiseMemoAdaptive(on);
				} else if (a[1].equals("memosize")) {
					dev.extremehorizons.gen.SeedContext.noiseMemoSize(Integer.parseInt(a[2]));
				} else if (a[1].equals("memo")) {
					dev.extremehorizons.gen.SeedContext.noiseMemo(on);
				} else if (a[1].equals("blended")) {
					dev.extremehorizons.gen.SeedContext.fastBlended(on);
				} else {
					dev.extremehorizons.gen.SeedContext.fastEnd(on);
				}
				return true;
			};
			case "blendcheck" -> mc -> {
				// blendcheck [samples]: FastNoise.Blended against this dimension's BlendedNoise
				var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
				if (ctx != null) {
					result(ctx.blendCheck(a.length > 1 ? Integer.parseInt(a[1]) : 20000));
				}
				return true;
			};
			case "endcheck" -> mc -> {
				// endcheck [samples]: FastEndIslands against the game's End island function (this world's seed)
				var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
				if (ctx != null) {
					result(dev.extremehorizons.gen.SeedContext.endCheck(ctx.seed, a.length > 1 ? Integer.parseInt(a[1]) : 20000));
				}
				return true;
			};
			case "watersample" -> mc -> {
				// watersample on|off: far water tops in the per-quad cull's no-pixel-centre test (LodRenderer)
				dev.extremehorizons.render.LodRenderer.debugNoWaterSample = a[1].equals("off");
				return true;
			};
			case "opendepth" -> mc -> {
				// opendepth on|off: the open sections' depth pre-pass without a discard (IrisDhPath.terrainDepthOpen)
				dev.extremehorizons.compat.iris.IrisDhPath.debugNoOpenDepth = a[1].equals("off");
				return true;
			};
			case "smallfactor" -> mc -> {
				dev.extremehorizons.render.LodRenderer.debugSmallFactor = Float.parseFloat(a[1]);
				return true;
			};
			case "bobforce" -> mc -> {
				// bobforce <bob> <walk distance> | off: view bobbing as a walking player has it, held still
				forceBob = a[1].equals("off") ? null : new float[] {Float.parseFloat(a[1]), Float.parseFloat(a[2])};
				return true;
			};
			case "cullstats" -> mc -> {
				// cullstats on|off: the culls' statistics counters (perf quads= / occludedSections=, qpass) - off by default
				dev.extremehorizons.render.LodRenderer.debugCullStats = a[1].equals("on");
				return true;
			};
			case "tightbox" -> mc -> {
				// tightbox on|off: the section cull's box = the quads' box (SectionMesh.bounds) or the whole section
				dev.extremehorizons.render.LodRenderer.debugWholeBoxes = a[1].equals("off");
				return true;
			};
			case "qtests" -> mc -> {
				// qtests <bits>: per-quad cull tests off (1 frustum, 2 facing, 4 pyramid)
				dev.extremehorizons.render.LodRenderer.debugQuadTests = Integer.parseInt(a[1]);
				return true;
			};
			case "qsecond" -> mc -> {
				// qsecond draw | stats | off: the per-quad cull's second pass draws / only counts / does not run
				dev.extremehorizons.render.LodRenderer.debugSecondStatsOnly = a[1].equals("stats") || a[1].equals("nohiz") || a[1].equals("noloop");
				dev.extremehorizons.render.LodRenderer.debugSecondNoHiz = a[1].equals("nohiz");
				dev.extremehorizons.render.LodRenderer.debugSecondNoLoop = a[1].equals("noloop");
				dev.extremehorizons.render.LodRenderer.debugNoSecond = a[1].equals("off");
				return true;
			};
			case "maxlevel" -> mc -> {
				// maxlevel <n>: only LOD levels up to n drawn (255 = all): the GPU cost of each level by difference
				dev.extremehorizons.render.LodRenderer.debugMaxLevel = Integer.parseInt(a[1]);
				log("max level " + a[1]);
				return true;
			};
			case "hashedtrees" -> mc -> {
				// hashedtrees on|off: the finest rings with the hashed trees as before R125 (A/B of TreeLayer; nodes built from then on)
				LodManager.debugHashedTrees = a[1].equals("on");
				log("hashed trees " + LodManager.debugHashedTrees);
				return true;
			};
			case "treealone" -> mc -> {
				// treealone on|off: every chunk's trees placed without its neighbours' (A/B; trees made from then on)
				dev.extremehorizons.gen.structure.TreeLayer.neighbourOrder = !a[1].equals("on");
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				if (tl != null) {
					tl.forget();
				}
				return true;
			};
			case "treestats" -> mc -> {
				// treestats: what the world's own trees in the LODs cost (TreeLayer)
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				result(tl == null ? "treestats: no tree layer" : "treestats " + tl.stats());
				return true;
			};
			case "treediff" -> {
				// treediff <radius chunks>: trunk feet (the lowest log of each trunk) of the real chunks around the player
				// against TreeLayer's, chunk by chunk (the server makes the chunks: on a copy of a save only)
				int r = Integer.parseInt(a[1]);
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				boolean[] started = {false};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var server = mc.getSingleplayerServer();
						var sl = server.getLevel(mc.level.dimension());
						var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						server.execute(() -> {
							java.util.HashSet<Long> real = new java.util.HashSet<>();
							java.util.HashMap<Long, Integer> realY = new java.util.HashMap<>();
							// the real ground under the trees per column (the highest block that is no tree part, plant or air)
							java.util.HashMap<Long, Integer> groundY = new java.util.HashMap<>();
							var p = new net.minecraft.core.BlockPos.MutableBlockPos();
							for (int cz = pcz - r; cz <= pcz + r; cz++) {
								for (int cx = pcx - r; cx <= pcx + r; cx++) {
									var ch = sl.getChunk(cx, cz);
									for (int z = 0; z < 16; z++) {
										for (int x = 0; x < 16; x++) {
											int wx = (cx << 4) + x, wz = (cz << 4) + z;
											int top = ch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z);
											int g = Integer.MIN_VALUE;
											for (int y = top; y > top - 60; y--) {
												var st = ch.getBlockState(p.set(wx, y, wz));
												if (!st.isAir() && !st.is(net.minecraft.tags.BlockTags.LOGS) && !st.is(net.minecraft.tags.BlockTags.LEAVES)
													&& st.blocksMotion() && !st.is(net.minecraft.world.level.block.Blocks.MUSHROOM_STEM)
													&& !(st.getBlock() instanceof net.minecraft.world.level.block.HugeMushroomBlock)) {
													g = y;
													break;
												}
											}
											if (g == Integer.MIN_VALUE) {
												continue;
											}
											long k = (long) wx << 32 | (wz & 0xFFFFFFFFL);
											groundY.put(k, g);
											var foot = ch.getBlockState(p.set(wx, g + 1, wz));
											if (foot.is(net.minecraft.tags.BlockTags.LOGS) || foot.is(net.minecraft.world.level.block.Blocks.MUSHROOM_STEM)) {
												real.add(k);
												realY.put(k, g + 1);
											}
										}
									}
								}
							}
							Thread t = new Thread(() -> {
								try {
									if (tl == null) {
										result("treediff: no tree layer");
										return;
									}
									tl.prepare(pcx - r - 1, pcz - r - 1, pcx + r + 1, pcz + r + 1); // (R147 ordered: nearest first, as the server)
									var mats = dev.extremehorizons.data.MaterialRegistry.get();
									java.util.HashMap<Long, Integer> logs = new java.util.HashMap<>();
									java.util.HashSet<Long> logAt = new java.util.HashSet<>();
									for (int cz = pcz - r - 1; cz <= pcz + r + 1; cz++) {
										for (int cx = pcx - r - 1; cx <= pcx + r + 1; cx++) {
											int[] b = tl.blocksOf(cx, cz);
											for (int k = 0; k < b.length; k += 4) {
												var st = mats.stateOf(b[k + 3]);
												if (st.is(net.minecraft.tags.BlockTags.LOGS) || st.is(net.minecraft.world.level.block.Blocks.MUSHROOM_STEM)) {
													long key = (long) b[k] << 32 | (b[k + 2] & 0xFFFFFFFFL);
													Integer g = groundY.get(key);
													// a trunk's foot: a log standing on the real ground (within a block: the predicted ground may be off)
													if (g != null && Math.abs(b[k + 1] - (g + 1)) <= 1) {
														logs.merge(key, b[k + 1], Math::min);
													}
												}
											}
										}
									}
									int x0 = (pcx - r) << 4, x1 = ((pcx + r) << 4) + 15, z0 = (pcz - r) << 4, z1 = ((pcz + r) << 4) + 15;
									java.util.HashSet<Long> pred = new java.util.HashSet<>();
									for (var e : logs.entrySet()) {
										long k = e.getKey();
										int wx = (int) (k >> 32), wz = (int) k;
										if (wx >= x0 && wx <= x1 && wz >= z0 && wz <= z1) {
											pred.add(k);
										}
									}
									int both = 0, sameY = 0, near = 0;
									StringBuilder miss = new StringBuilder(), extra = new StringBuilder();
									for (long k : real) {
										if (pred.contains(k)) {
											both++;
											if (logs.get(k).intValue() == realY.get(k)) {
												sameY++;
											}
										} else {
											boolean n = false;
											int wx = (int) (k >> 32), wz = (int) k;
											for (int dz = -2; dz <= 2 && !n; dz++) {
												for (int dx = -2; dx <= 2 && !n; dx++) {
													n = pred.contains((long) (wx + dx) << 32 | ((wz + dz) & 0xFFFFFFFFL));
												}
											}
											if (n) {
												near++;
											}
											if (miss.length() < 600) {
												miss.append(' ').append(wx).append(',').append(realY.get(k)).append(',').append(wz);
											}
										}
									}
									for (long k : pred) {
										if (!real.contains(k) && extra.length() < 600) {
											extra.append(' ').append((int) (k >> 32)).append(',').append(logs.get(k)).append(',').append((int) k);
										}
									}
									result(String.format(java.util.Locale.ROOT, "treediff %d chunks: trunk columns real %d predicted %d, same column %d (%.1f%% of real; same foot y %d), within 2 blocks %d more | missed:%s | extra:%s",
										(2 * r + 1) * (2 * r + 1), real.size(), pred.size(), both, 100.0 * both / Math.max(1, real.size()), sameY, near, miss, extra));
								} catch (Throwable e) {
									log("treediff failed: " + e);
									e.printStackTrace();
								} finally {
									done.set(true);
								}
							}, "eh-treediff");
							t.setDaemon(true);
							t.start();
						});
					}
					return done.get();
				};
			}
			case "treecmp" -> {
				// treecmp <radius chunks> (R152): the world's trunks, logs, leaves and plants around the player against
				// TreeLayer's, block by block (TreeCompare) - position and look
				int r = Integer.parseInt(a[1]);
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				boolean[] started = {false};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var server = mc.getSingleplayerServer();
						var sl = server.getLevel(mc.level.dimension());
						var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						double px = mc.player.getX(), pz = mc.player.getZ();
						server.execute(() -> {
							int gy = sl.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, (int) Math.floor(px), (int) Math.floor(pz));
							TreeCompare.Real real = TreeCompare.real(sl, pcx, pcz, r, px, gy, pz);
							Thread t = new Thread(() -> {
								try {
									result(tl == null ? "treecmp: no tree layer" : TreeCompare.compare(real, tl, pcx, pcz, r, a.length > 2 && a[2].equals("v")));
								} catch (Throwable e) {
									log("treecmp failed: " + e);
									e.printStackTrace();
								} finally {
									done.set(true);
								}
							}, "eh-treecmp");
							t.setDaemon(true);
							t.start();
						});
					}
					return done.get();
				};
			}
			case "treerecord" -> mc -> {
				// treerecord on|off (R147): record the order the server decorates chunks in (for treemode 2, the replay)
				dev.extremehorizons.gen.structure.TreeLayer.recordOrder = a[1].equals("on");
				if (a[1].equals("on")) {
					dev.extremehorizons.gen.structure.TreeLayer.clearRecorded();
				}
				log("treerecord " + a[1] + ", recorded " + dev.extremehorizons.gen.structure.TreeLayer.recorded());
				return true;
			};
			case "featrec" -> mc -> {
				// featrec on|off|clear (R152): record every top-level feature placement, real and LOD (FeatureRecord)
				if (a[1].equals("clear")) {
					FeatureRecord.clear();
				} else {
					FeatureRecord.on = a[1].equals("on");
				}
				log("featrec " + a[1] + " - " + FeatureRecord.stats());
				return true;
			};
			case "featcmp" -> {
				// featcmp <radius chunks> [name filter|-] [v] (R152): the LOD trees made again with recording on around the
				// player, then per feature their placements against the real server's (FeatureRecord.compare)
				int r = Integer.parseInt(a[1]);
				String filter = a.length > 2 && !a[2].equals("-") ? a[2] : null;
				// (s: the ordered attempts per chunk, world against LOD, to where they part - FeatureRecord.sequences)
				boolean seqs = a.length > 3 && a[3].equals("s") && filter != null;
				boolean verbose = a.length > 3 && (a[3].equals("v") || seqs);
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				boolean[] started = {false};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						var reg = mc.getSingleplayerServer().registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE);
						Thread t = new Thread(() -> {
							try {
								if (tl == null) {
									result("featcmp: no tree layer");
									return;
								}
								FeatureRecord.LOD.clear();
								tl.forget();
								boolean was = FeatureRecord.on;
								FeatureRecord.on = true;
								dev.extremehorizons.gen.structure.TreeLayer.keepContext = verbose;
								tl.prepare(pcx - r - 1, pcz - r - 1, pcx + r + 1, pcz + r + 1);
								FeatureRecord.on = was;
								if (verbose) {
									// (the client's chunk: the server's getChunkNow is null off its thread - "world: not loaded" everywhere)
									var clv = mc.level;
									FeatureRecord.probe = p -> {
										var ch = clv.getChunkSource().getChunk(p[0] >> 4, p[2] >> 4, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
										var bp = new net.minecraft.core.BlockPos.MutableBlockPos();
										java.util.function.Function<net.minecraft.world.level.block.state.BlockState, String> nm = st ->
											net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
										String w = ch == null ? " | world: not loaded" : String.format(Locale.ROOT, " | world now: y-1 %s, y %s, y+1 %s",
											nm.apply(ch.getBlockState(bp.set(p[0], p[1] - 1, p[2]))), nm.apply(ch.getBlockState(bp.set(p[0], p[1], p[2]))),
											nm.apply(ch.getBlockState(bp.set(p[0], p[1] + 1, p[2]))));
										return tl.debugColumn(p[0], p[1], p[2]) + w;
									};
								}
								result(seqs ? FeatureRecord.sequences(reg, pcx, pcz, r, filter, 8) : FeatureRecord.compare(reg, pcx, pcz, r, filter, verbose));
								FeatureRecord.probe = null;
								dev.extremehorizons.gen.structure.TreeLayer.keepContext = false;
							} catch (Throwable e) {
								log("featcmp failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-featcmp");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "featcmpx" -> {
				// featcmpx <radius chunks> [name filter|-] [v] (R152): the exact generator (the world's own generator on
				// private chunks, its tiles decorated nearest the player first) against the real server, per feature
				int r = Integer.parseInt(a[1]);
				String filter = a.length > 2 && !a[2].equals("-") ? a[2] : null;
				boolean verbose = a.length > 3 && a[3].equals("v");
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				boolean[] started = {false};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var ex = LodManager.get() == null ? null : LodManager.get().exactGenerator();
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						double px = mc.player.getX(), pz = mc.player.getZ();
						var reg = mc.getSingleplayerServer().registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE);
						Thread t = new Thread(() -> {
							try {
								if (ex == null) {
									result("featcmpx: no exact generator");
									return;
								}
								FeatureRecord.EXACT.clear();
								boolean was = FeatureRecord.on;
								FeatureRecord.on = true;
								int T = dev.extremehorizons.gen.exact.ExactGenerator.TILE;
								for (int tz = Math.floorDiv(pcz - r, T); tz <= Math.floorDiv(pcz + r, T); tz++) {
									for (int tx = Math.floorDiv(pcx - r, T); tx <= Math.floorDiv(pcx + r, T); tx++) {
										ex.generate(tx, tz, px, pz);
									}
								}
								FeatureRecord.on = was;
								result(FeatureRecord.compare(reg, pcx, pcz, r, filter, verbose, FeatureRecord.EXACT));
							} catch (Throwable e) {
								log("featcmpx failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-featcmpx");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "surfhint" -> mc -> {
				// surfhint on|off (R152f): the fine levels' surface searches start from the 16-block lattice (surfaceHinted)
				dev.extremehorizons.gen.SeedContext.ColumnSampler.hinted = a[1].equals("on");
				log("surfhint " + a[1]);
				return true;
			};
			case "surfnear" -> mc -> {
				// surfnear on|off (R152): hinted columns probed at the hint first (ColumnSampler.searchNear) or from 2 over it
				dev.extremehorizons.gen.SeedContext.ColumnSampler.nearSearch = a[1].equals("on");
				log("surfnear " + a[1]);
				return true;
			};
			case "surfdiff" -> mc -> {
				// surfdiff <columns> <spacing> [offset] (R152f): random columns around the player searched both ways (before /
				// hinted) at precision max(1, spacing/2) with the terrain blended as at that spacing: same answers, probes
				var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
				if (ctx == null) {
					log("surfdiff: no seed context");
					return true;
				}
				int n = Integer.parseInt(a[1]), sp = Integer.parseInt(a[2]), off = a.length > 3 ? Integer.parseInt(a[3]) : 0;
				var s = ctx.sampler();
				s.setSampleSpacing(sp);
				java.util.Random r = new java.util.Random(152);
				int same = 0, near = 0, far = 0;
				long eo = 0, eh = 0;
				StringBuilder ex = new StringBuilder();
				for (int i = 0; i < n; i++) {
					int x = mc.player.getBlockX() + off + r.nextInt(4096) - 2048, z = mc.player.getBlockZ() + r.nextInt(4096) - 2048;
					int[] v = s.surfaceBoth(x, z, Math.max(1, sp / 2));
					eo += v[2];
					eh += v[3];
					int d = Math.abs(v[0] - v[1]);
					if (d == 0) {
						same++;
					} else if (d <= Math.max(1, sp / 2)) {
						near++;
					} else {
						far++;
						if (ex.length() < 600) {
							ex.append(' ').append(x).append(',').append(z).append(':').append(v[0]).append('/').append(v[1]);
						}
					}
				}
				result(String.format(java.util.Locale.ROOT, "surfdiff %d columns at spacing %d: same %.1f%%, within precision %.1f%%, farther %.1f%% | probes a column before %.2f, hinted %.2f |%s",
					n, sp, 100.0 * same / n, 100.0 * near / n, 100.0 * far / n, eo / (double) n, eh / (double) n, ex));
				return true;
			};
			case "ruleground" -> mc -> {
				// ruleground on|off|show (R152): the LOD terrain's ground of modded biomes (and all, where the surface rule is
				// replaced) from the surface rules (RuleGround), or the palettes' own; show: what was worked out
				if (!a[1].equals("show")) {
					dev.extremehorizons.gen.RuleGround.on = a[1].equals("on");
				}
				result(dev.extremehorizons.gen.RuleGround.describe());
				return true;
			};
			case "orderdump" -> mc -> {
				// orderdump <r> (R152): the server's decoration order around the player (treerecord on), as ranks
				result(dev.extremehorizons.gen.structure.TreeLayer.orderDump(mc.player.getBlockX() >> 4, mc.player.getBlockZ() >> 4, Integer.parseInt(a[1]))
					+ " | " + dev.extremehorizons.core.ParallelSteps.orderStats());
				return true;
			};
			case "orderedfeatures" -> mc -> {
				// orderedfeatures on|off (R152): the server's features nearest the player first (ParallelSteps waits) or as
				// the chunk locks let them through
				dev.extremehorizons.core.EhConfig.get().orderedFeatures = a[1].equals("on");
				log("orderedfeatures " + a[1] + " | " + dev.extremehorizons.core.ParallelSteps.orderStats());
				return true;
			};
			case "orderradius" -> mc -> {
				// orderradius <r> (R152): how far the nearer chunks a FEATURES step waits for may be (1: the neighbours)
				dev.extremehorizons.core.ParallelSteps.ORDER_RADIUS = Integer.parseInt(a[1]);
				log("orderradius " + a[1]);
				return true;
			};
			case "ordertimeout" -> mc -> {
				// ordertimeout <ms> (R152): how long a FEATURES step waits for nearer chunks at most
				dev.extremehorizons.core.ParallelSteps.ORDER_TIMEOUT_NANOS = Long.parseLong(a[1]) * 1_000_000L;
				log("ordertimeout " + a[1]);
				return true;
			};
			case "treesub" -> mc -> {
				// treesub on|off (R152): the biomes just under the ground count for a chunk's features (cave biomes' moss)
				dev.extremehorizons.gen.structure.TreeLayer.subsurfaceBiomes = a[1].equals("on");
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				if (tl != null) {
					tl.forget();
				}
				log("treesub " + a[1]);
				return true;
			};
			case "treesettled" -> mc -> {
				// treesettled on|off (R152): the trees' live heightmaps go below a ground top a feature replaced with water / air
				dev.extremehorizons.gen.structure.StampWorld.settledGround = a[1].equals("on");
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				if (tl != null) {
					tl.forget();
				}
				log("treesettled " + a[1]);
				return true;
			};
			case "autoslots" -> mc -> {
				// autoslots <n> (R152): slots of each per-column cache of a y-free density subtree (DensityWrap.Auto)
				dev.extremehorizons.gen.SeedContext.setAutoSlots(Integer.parseInt(a[1]));
				log("autoslots " + a[1]);
				return true;
			};
			case "ordercoming" -> mc -> {
				// ordercoming on|off (R152): also wait for nearer chunks whose features are not handed in yet but will be
				dev.extremehorizons.core.ParallelSteps.ORDER_COMING = a[1].equals("on");
				log("ordercoming " + a[1]);
				return true;
			};
			case "ordersoft" -> mc -> {
				// ordersoft on|off (R152): chunks 2 off waited for only while their step is queued or running
				dev.extremehorizons.core.ParallelSteps.ORDER_SOFT = a[1].equals("on");
				log("ordersoft " + a[1]);
				return true;
			};
			case "treelive" -> mc -> {
				// treelive on|off (R152): the LOD trees' order by GenOrder's live priority or by the keys made with the entries
				dev.extremehorizons.gen.structure.TreeLayer.liveOrder = a[1].equals("on");
				log("treelive " + a[1]);
				return true;
			};
			case "rulecheck" -> mc -> {
				// rulecheck <columns> <radius> [noise id] (R152): random columns around the player - the world's top solid block
				// (client chunk, plants / snow layers / trees skipped) against the LOD's surface rules there (the top block at the
				// world's height), both biomes, and a noise's value (the rules' noise_threshold reads it at y 0)
				int n = Integer.parseInt(a[1]), rad = Integer.parseInt(a[2]);
				var slv = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				var seedCtx = LodManager.get() == null ? null : LodManager.get().seedContext();
				var sr = seedCtx == null ? null : dev.extremehorizons.gen.SurfaceRuleSampler.forThread(slv, seedCtx);
				if (sr == null) {
					log("rulecheck: no rule sampler");
					return true;
				}
				net.minecraft.world.level.levelgen.synth.NormalNoise nz = a.length > 3 ? slv.getChunkSource().randomState().getOrCreateNoise(
					net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.NOISE, net.minecraft.resources.Identifier.parse(a[3]))) : null;
				java.util.Random rnd = new java.util.Random(n * 31L + rad);
				java.util.function.Function<net.minecraft.world.level.block.state.BlockState, String> nm = st ->
					net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
				java.util.function.Function<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>, String> bn = h ->
					h.unwrapKey().map(k -> k.identifier().getPath()).orElse("?");
				var bp = new net.minecraft.core.BlockPos.MutableBlockPos();
				int same = 0, diff = 0, biomeDiff = 0, done = 0;
				java.util.Map<String, Integer> pairs = new java.util.TreeMap<>();
				StringBuilder ex = new StringBuilder();
				int px = mc.player.getBlockX(), pz = mc.player.getBlockZ();
				for (int i = 0; i < n * 4 && done < n; i++) {
					int x = px + rnd.nextInt(2 * rad + 1) - rad, z = pz + rnd.nextInt(2 * rad + 1) - rad;
					var ch = mc.level.getChunkSource().getChunk(x >> 4, z >> 4, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false);
					if (ch == null) {
						continue;
					}
					int y = ch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
					net.minecraft.world.level.block.state.BlockState w = null;
					for (; y > mc.level.getMinY(); y--) {
						var st = ch.getBlockState(bp.set(x, y, z));
						if (st.isAir() || st.canBeReplaced() || st.is(net.minecraft.tags.BlockTags.LEAVES) || st.is(net.minecraft.tags.BlockTags.LOGS)
							|| !st.getFluidState().isEmpty()) {
							continue;
						}
						w = st;
						break;
					}
					if (w == null) {
						continue;
					}
					done++;
					// (the chunk's terrain heights for the rules' steep test: the top solid block of each column, as above)
					final var fch = ch;
					final int bx = x & ~15, bz = z & ~15;
					var l = sr.at((lx, lz) -> {
						var q = new net.minecraft.core.BlockPos.MutableBlockPos();
						int yy = fch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, lx, lz);
						for (; yy > mc.level.getMinY(); yy--) {
							var st = fch.getBlockState(q.set(bx + lx, yy, bz + lz));
							if (!(st.isAir() || st.canBeReplaced() || st.is(net.minecraft.tags.BlockTags.LEAVES) || st.is(net.minecraft.tags.BlockTags.LOGS)
								|| !st.getFluidState().isEmpty())) {
								break;
							}
						}
						return yy + 1;
					}, x, y, z, 1, Integer.MIN_VALUE);
					String wn = nm.apply(w), ln = l == null ? "(default)" : nm.apply(l);
					String wb = bn.apply(mc.level.getBiome(bp.set(x, y, z))), lb = bn.apply(sr.biomeAt(x, y, z));
					if (!wb.equals(lb)) {
						biomeDiff++;
					}
					if (wn.equals(ln)) {
						same++;
					} else {
						diff++;
						pairs.merge(wn + ">" + ln, 1, Integer::sum);
						if (ex.length() < 3000) {
							ex.append(String.format(Locale.ROOT, "\n  %d %d %d world %s (%s) lod %s (%s)%s", x, y, z, wn, wb, ln, lb,
								nz == null ? "" : String.format(Locale.ROOT, " noise %.3f", nz.getValue(x, 0, z))));
						}
					}
				}
				result(String.format(Locale.ROOT, "rulecheck %d columns: top block same %d, other %d, biome other %d | %s%s", done, same, diff, biomeDiff, pairs, ex));
				return true;
			};
			case "featdebug" -> mc -> {
				// featdebug <feature name text> [dx dz] (R152): the player's chunk (+ offset) alone, the matching placed features
				// modifier by modifier: positions left after each, where they all dropped (TreeLayer.debugFeature)
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				if (tl == null) {
					log("featdebug: no tree layer");
					return true;
				}
				int cx = (mc.player.getBlockX() >> 4) + (a.length > 3 ? Integer.parseInt(a[2]) : 0), cz = (mc.player.getBlockZ() >> 4) + (a.length > 3 ? Integer.parseInt(a[3]) : 0);
				// (featdebug <name> <dx> <dz> ctx: over the chunks the layer decides before it)
				result(tl.debugFeature(a[1], cx, cz, a.length > 4 && a[4].equals("ctx")));
				return true;
			};
			case "treeprep" -> {
				// treeprep <radius chunks> (R152e): the tree layer's chunks around the player decided from nothing, timed
				int r = Integer.parseInt(a[1]);
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				boolean[] started = {false};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								if (tl != null) {
									long t0 = System.nanoTime();
									tl.prepare(pcx - r, pcz - r, pcx + r, pcz + r);
									result(String.format(Locale.ROOT, "treeprep %d: %d chunks in %.2f s", r, (2 * r + 1) * (2 * r + 1), (System.nanoTime() - t0) / 1e9));
								}
							} catch (Throwable e) {
								log("treeprep failed: " + e);
							} finally {
								done.set(true);
							}
						}, "eh-treeprep");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "treelegacy" -> mc -> {
				// treelegacy on|off (R152, before the world opens): the LOD trees as before R152 in this build (palettes,
				// LM + VEG only, flat feature presence, old heightmaps, no plants, plain surface search) - before/after sweeps
				boolean on = a[1].equals("on");
				dev.extremehorizons.gen.structure.TreeLayer.legacy = on;
				dev.extremehorizons.gen.structure.StampWorld.legacyHeights = on;
				dev.extremehorizons.gen.structure.TreeLayer.surfaceRules = !on;
				dev.extremehorizons.gen.structure.TreeLayer.plants = !on;
				dev.extremehorizons.gen.SeedContext.ColumnSampler.hinted = !on;
				dev.extremehorizons.gen.RuleGround.on = !on;
				log("treelegacy " + a[1]);
				return true;
			};
			case "treetop" -> mc -> {
				// treetop on|off (R152, before the world opens): the top layer's surface features run with the trees too
				dev.extremehorizons.gen.structure.TreeLayer.topLayer = !a[1].equals("off");
				dev.extremehorizons.gen.structure.TreeLayer.topLayerAll = a[1].equals("all");
				log("treetop " + a[1]);
				return true;
			};
			case "treesteps" -> mc -> {
				// treesteps all|trees (R152, before the world opens): the trees run with the surface features of every step, or
				// with the tree features alone outside local modifications / vegetal
				dev.extremehorizons.gen.structure.TreeLayer.allSteps = a[1].equals("all");
				log("treesteps " + a[1]);
				return true;
			};
			case "treeplants" -> mc -> {
				// treeplants on|off (R152): the vegetal step's plants kept with the trees (drawn at level 0), or trees only
				dev.extremehorizons.gen.structure.TreeLayer.plants = a[1].equals("on");
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				if (tl != null) {
					tl.forget();
				}
				log("treeplants " + a[1]);
				return true;
			};
			case "treerules" -> mc -> {
				// treerules on|off (R152): the trees' ground blocks from the world's surface rules, or the biome palettes
				dev.extremehorizons.gen.structure.TreeLayer.surfaceRules = a[1].equals("on");
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				if (tl != null) {
					tl.forget();
				}
				log("treerules " + a[1]);
				return true;
			};
			case "treeground" -> mc -> {
				// treeground exact|lattice (R147): the ordered trees' ground in every column searched, or the lattice estimate
				dev.extremehorizons.gen.structure.TreeLayer.exactGroundAll = a[1].equals("exact");
				return true;
			};
			case "aboveonly" -> mc -> {
				// aboveonly on|off (R147): past the shaderpack's fade radius, LOD over the real columns' highest block dropped
				dev.extremehorizons.render.VanillaCoverage.debugNoAboveOnly = !a[1].equals("on");
				return true;
			};
			case "treemode" -> mc -> {
				// treemode 0|1 (R147): the world's own trees made per chunk alone (R125) or in the server's order over the chunks
				// decided before (TreeLayer.mode); everything made again when next asked for
				dev.extremehorizons.gen.structure.TreeLayer.mode = Integer.parseInt(a[1]);
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				if (tl != null) {
					tl.forget();
				}
				log("treemode " + a[1]);
				return true;
			};
			case "treediffx" -> {
				// treediffx <radius chunks> (R147): like treediff, the trunk feet the EXACT generator (the world's own
				// generator on private chunks, its tiles decorated nearest the player first) puts there - the ceiling of a
				// predictor over the real terrain and features
				int r = Integer.parseInt(a[1]);
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				boolean[] started = {false};
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var server = mc.getSingleplayerServer();
						var sl = server.getLevel(mc.level.dimension());
						var ex = LodManager.get() == null ? null : LodManager.get().exactGenerator();
						int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
						double px = mc.player.getX(), pz = mc.player.getZ();
						server.execute(() -> {
							java.util.HashSet<Long> real = new java.util.HashSet<>();
							var p = new net.minecraft.core.BlockPos.MutableBlockPos();
							for (int cz = pcz - r; cz <= pcz + r; cz++) {
								for (int cx = pcx - r; cx <= pcx + r; cx++) {
									var ch = sl.getChunk(cx, cz);
									for (int z = 0; z < 16; z++) {
										for (int x = 0; x < 16; x++) {
											int wx = (cx << 4) + x, wz = (cz << 4) + z;
											int top = ch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z);
											for (int y = top; y > top - 60; y--) {
												var st = ch.getBlockState(p.set(wx, y, wz));
												if (!st.isAir() && !st.is(net.minecraft.tags.BlockTags.LOGS) && !st.is(net.minecraft.tags.BlockTags.LEAVES)
													&& st.blocksMotion() && !st.is(net.minecraft.world.level.block.Blocks.MUSHROOM_STEM)
													&& !(st.getBlock() instanceof net.minecraft.world.level.block.HugeMushroomBlock)) {
													var foot = ch.getBlockState(p.set(wx, y + 1, wz));
													if (foot.is(net.minecraft.tags.BlockTags.LOGS) || foot.is(net.minecraft.world.level.block.Blocks.MUSHROOM_STEM)) {
														real.add((long) wx << 32 | (wz & 0xFFFFFFFFL));
													}
													break;
												}
											}
										}
									}
								}
							}
							Thread t = new Thread(() -> {
								try {
									if (ex == null) {
										result("treediffx: no exact generator");
										return;
									}
									var mats = dev.extremehorizons.data.MaterialRegistry.get();
									java.util.HashSet<Long> pred = new java.util.HashSet<>();
									int T = dev.extremehorizons.gen.exact.ExactGenerator.TILE;
									long t0 = System.nanoTime();
									int tiles = 0;
									for (int tz = Math.floorDiv(pcz - r, T); tz <= Math.floorDiv(pcz + r, T); tz++) {
										for (int tx = Math.floorDiv(pcx - r, T); tx <= Math.floorDiv(pcx + r, T); tx++) {
											tiles++;
											for (var c : ex.generate(tx, tz, px, pz)) {
												if (Math.abs(c.cx - pcx) > r || Math.abs(c.cz - pcz) > r) {
													continue;
												}
												for (int ci = 0; ci < 256; ci++) {
													int[] col = c.column(ci);
													if (col == null) {
														continue;
													}
													int above = 0; // the material of the run over the current one
													for (int k = 0; k + 1 < col.length; k += 2) {
														int m = col[k] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
														var st = m == 0 ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : mats.stateOf(m);
														if (m != 0 && !st.is(net.minecraft.tags.BlockTags.LOGS) && !st.is(net.minecraft.tags.BlockTags.LEAVES)
															&& st.blocksMotion() && !st.is(net.minecraft.world.level.block.Blocks.MUSHROOM_STEM)
															&& !(st.getBlock() instanceof net.minecraft.world.level.block.HugeMushroomBlock)) {
															var fs = above == 0 ? null : mats.stateOf(above);
															if (fs != null && (fs.is(net.minecraft.tags.BlockTags.LOGS) || fs.is(net.minecraft.world.level.block.Blocks.MUSHROOM_STEM))) {
																int wx = (c.cx << 4) + (ci & 15), wz = (c.cz << 4) + (ci >> 4);
																pred.add((long) wx << 32 | (wz & 0xFFFFFFFFL));
															}
															break;
														}
														above = m;
													}
												}
											}
										}
									}
									int both = 0, near = 0;
									for (long k : real) {
										if (pred.contains(k)) {
											both++;
										} else {
											boolean n = false;
											int wx = (int) (k >> 32), wz = (int) k;
											for (int dz = -2; dz <= 2 && !n; dz++) {
												for (int dx = -2; dx <= 2 && !n; dx++) {
													n = pred.contains((long) (wx + dx) << 32 | ((wz + dz) & 0xFFFFFFFFL));
												}
											}
											near += n ? 1 : 0;
										}
									}
									result(String.format(java.util.Locale.ROOT, "treediffx %d chunks (%d exact tiles, %.1f s): trunk columns real %d predicted %d, same column %d (%.1f%% of real), within 2 blocks %d more",
										(2 * r + 1) * (2 * r + 1), tiles, (System.nanoTime() - t0) / 1e9, real.size(), pred.size(), both, 100.0 * both / Math.max(1, real.size()), near));
								} catch (Throwable e) {
									log("treediffx failed: " + e);
									e.printStackTrace();
								} finally {
									done.set(true);
								}
							}, "eh-treediffx");
							t.setDaemon(true);
							t.start();
						});
					}
					return done.get();
				};
			}
			case "treeforget" -> mc -> {
				var tl = LodManager.get() == null ? null : LodManager.get().treeLayer();
				if (tl != null) {
					tl.forget();
				}
				return true;
			};
			case "islandprobe" -> mc -> {
				// islandprobe <x0> <z0> <count> <step>: floating islands as the levels sample them: tops and undersides of a
				// grid of columns with the terrain blended between noise cells (levels 0-3) and without (levels 4+)
				var ctx = LodManager.get() == null ? null : LodManager.get().seedContext();
				if (ctx == null) {
					log("islandprobe: no seed generation");
					return true;
				}
				int x0 = Integer.parseInt(a[1]), z0 = Integer.parseInt(a[2]), count = Integer.parseInt(a[3]), step = Integer.parseInt(a[4]);
				var s = ctx.sampler();
				StringBuilder sb = new StringBuilder("islandprobe at " + x0 + " " + z0 + ", " + count + "x" + count + " every " + step + ", minY " + ctx.minY);
				int[][] modes = {{1, 1}, {8, 4}, {16, 8}, {16, 1}, {32, 16}};
				for (int[] mode : modes) {
					s.setSampleSpacing(mode[0]);
					long n = 0, sumTop = 0, sumBottom = 0, sumThick = 0, atFloor = 0, thin = 0;
					int maxThick = 0;
					for (int j = 0; j < count; j++) {
						for (int i = 0; i < count; i++) {
							int x = x0 + i * step, z = z0 + j * step;
							int h = s.surface(x, z, mode[1]);
							if (h < ctx.minY) {
								continue;
							}
							int b = s.bottom(x, z, h, mode[1]);
							n++;
							sumTop += h;
							sumBottom += b;
							sumThick += h - b + 1;
							maxThick = Math.max(maxThick, h - b + 1);
							if (b <= ctx.minY) {
								atFloor++;
							}
							if (h - b + 1 <= 4) {
								thin++;
							}
						}
					}
					sb.append(String.format(Locale.ROOT, "%n  spacing %d precision %d: %d of %d columns have an island, top %.1f, underside %.1f, thick %.1f (max %d), %d down to the floor, %d at most 4 thick",
						mode[0], mode[1], n, count * count, n == 0 ? 0 : (double) sumTop / n, n == 0 ? 0 : (double) sumBottom / n, n == 0 ? 0 : (double) sumThick / n, maxThick, atFloor, thin));
				}
				result(sb.toString());
				return true;
			};
			case "structpick" -> {
				// structpick <fx> <fy> [radius chunks] [plane y]: where the ray through that point of the screen (from its middle,
				// in screen heights) meets the sea's surface (or the plane), and the structures the layer has around there
				double fx = Double.parseDouble(a[1]), fy = Double.parseDouble(a[2]);
				int radius = a.length > 3 ? Integer.parseInt(a[3]) : 3;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var layer = LodManager.get() == null ? null : LodManager.get().structureLayer();
						if (layer == null) {
							log("structpick: no structure layer");
							return true;
						}
						var cam = mc.gameRenderer.getMainCamera();
						double fov = Math.toRadians(mc.options.fov().get() / Math.max(1f, dev.extremehorizons.core.LodHooks.debugZoom));
						double t = Math.tan(fov / 2);
						// fx, fy: from the middle of the screen, in screen heights (right and down): the same point whatever the
						// window's width
						org.joml.Vector3f d = new org.joml.Vector3f((float) (fx * 2 * t), (float) (-fy * 2 * t), -1f).normalize();
						cam.rotation().transform(d);
						var from = cam.position();
						double plane = a.length > 4 ? Double.parseDouble(a[4]) : mc.level.getSeaLevel();
						if (d.y >= -1e-6) {
							result("structpick " + fx + " " + fy + ": the ray never comes down to y " + plane);
							return true;
						}
						double dist = (plane - from.y) / d.y;
						double hx = from.x + d.x * dist, hz = from.z + d.z * dist;
						int ccx = (int) Math.floor(hx) >> 4, ccz = (int) Math.floor(hz) >> 4;
						Thread th = new Thread(() -> {
							try {
								var found = layer.scan(ccx, ccz, radius, 0);
								StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "structpick %s %s: y %.0f at %.0f %.0f, %.0f blocks away; %d structures within %d chunks", fx,
									fy, plane, hx, hz, dist, found.size(), radius));
								for (Object[] f : found) {
									var m = (dev.extremehorizons.gen.structure.StructureModel) f[3];
									sb.append(String.format(Locale.ROOT, "%n  %s x %d..%d y %d..%d z %d..%d (%.0f blocks from the point), %d pieces, %d blocks, voxels", m.name, m.minX, m.maxX,
										m.minY, m.maxY, m.minZ, m.maxZ, Math.hypot((m.minX + m.maxX) / 2.0 - hx, (m.minZ + m.maxZ) / 2.0 - hz), m.pieces, m.blocks));
									for (int l = m.minLevel; l <= dev.extremehorizons.gen.structure.StructureModel.MAX_LEVEL; l++) {
										sb.append(" L").append(l).append('=').append(m.voxels(l));
									}
									sb.append(" | undrawn:").append(m.undrawn);
								}
								result(sb.toString());
							} catch (Throwable e) {
								log("structpick failed: " + e);
							} finally {
								done.set(true);
							}
						}, "eh-structpick");
						th.setDaemon(true);
						th.start();
					}
					return done.get();
				};
			}
			case "structcmp" -> {
				// structcmp <text> <min blocks> <max blocks>: the nearest such structure as the LODs make it (level 0, block for
				// block) against the world's own: its chunks are generated on the server, then every block of the model is
				// looked up there
				String text = a[1];
				int minB = Integer.parseInt(a[2]), maxB = Integer.parseInt(a[3]);
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var layer = LodManager.get() == null ? null : LodManager.get().structureLayer();
						var server = mc.getSingleplayerServer();
						if (layer == null || server == null) {
							log("structcmp: no structure layer");
							return true;
						}
						var dim = mc.level.dimension();
						int ccx = mc.player.getBlockX() >> 4, ccz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								Object[] f = layer.find(text, ccx, ccz, minB >> 4, maxB >> 4, 0);
								if (f == null) {
									result("structcmp " + text + ": none found");
									return;
								}
								var m = (dev.extremehorizons.gen.structure.StructureModel) f[3];
								var sl = server.getLevel(dim);
								long t0 = System.nanoTime();
								// the real chunks (generated in full, features and all)
								for (int cz = m.minZ >> 4; cz <= m.maxZ >> 4; cz++) {
									for (int cx = m.minX >> 4; cx <= m.maxX >> 4; cx++) {
										int fx = cx, fz = cz;
										server.submit(() -> sl.getChunk(fx, fz)).join();
									}
								}
								double genMs = (System.nanoTime() - t0) / 1e6;
								var mats = dev.extremehorizons.data.MaterialRegistry.get();
								int[] n = new int[8];
								java.util.Map<String, Integer> diffs = new java.util.HashMap<>();
								server.submit(() -> {
									var p = new net.minecraft.core.BlockPos.MutableBlockPos();
									m.forEach(0, (x, y, z, mat) -> {
										var real = sl.getBlockState(p.set(x, y, z));
										int rm = mats.idOf(real);
										byte rc = mats.classOf(rm);
										if (mat == 0 || mat == dev.extremehorizons.gen.structure.StructureModel.THIN) {
											n[4]++;
											if (rc != dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE) {
												n[5]++;
											}
											if (!real.getFluidState().isEmpty()) {
												n[6]++; // "cleared" in the LOD, water in the world: an air pocket in the sea
											}
											return;
										}
										if (mats.classOf(mat) == dev.extremehorizons.data.MaterialRegistry.CLASS_WATER) {
											n[7]++;
										}
										n[0]++;
										var want = mats.stateOf(mat);
										if (real.getBlock() == want.getBlock()) {
											n[1]++;
										} else if (rc == dev.extremehorizons.data.MaterialRegistry.CLASS_OPAQUE) {
											n[2]++;
											diffs.merge(want.getBlock().getDescriptionId().replace("block.minecraft.", "") + "->"
												+ real.getBlock().getDescriptionId().replace("block.minecraft.", ""), 1, Integer::sum);
										} else {
											n[3]++;
											diffs.merge(want.getBlock().getDescriptionId().replace("block.minecraft.", "") + "->(open)", 1, Integer::sum);
										}
									});
								}).join();
								StringBuilder top = new StringBuilder();
								diffs.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(8)
									.forEach(e -> top.append(' ').append(e.getKey()).append('=').append(e.getValue()));
								result(String.format(Locale.ROOT,
									"structcmp %s at %d %d y %d..%d (%d pieces): %d blocks drawn by the LOD (%d of them water): %.1f%% the same block in the world, %.1f%% another solid block, %.1f%% open there | %d cleared: %.1f%% open in the world, %d of them water there | real chunks %.0f ms | differences:%s | undrawn:%s",
									m.name, (m.minX + m.maxX) / 2, (m.minZ + m.maxZ) / 2, m.minY, m.maxY, m.pieces, n[0], n[7], 100.0 * n[1] / Math.max(1, n[0]),
									100.0 * n[2] / Math.max(1, n[0]), 100.0 * n[3] / Math.max(1, n[0]), n[4], 100.0 * n[5] / Math.max(1, n[4]), n[6], genMs, top, m.undrawn));
							} catch (Throwable e) {
								log("structcmp failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-structcmp");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "structbench" -> {
				// structbench <radius chunks> <level> [list]: every structure start within the radius made for that level on one
				// thread (StructureLayer.scan); the layer's per-set numbers, the wall time, and the biggest ones
				int radius = Integer.parseInt(a[1]), lvl = Integer.parseInt(a[2]);
				int list = a.length > 3 ? Integer.parseInt(a[3]) : 12;
				boolean[] started = {false};
				java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (!started[0]) {
						started[0] = true;
						var layer = LodManager.get() == null ? null : LodManager.get().structureLayer();
						if (layer == null) {
							log("structbench: no structure layer");
							return true;
						}
						int ccx = mc.player.getBlockX() >> 4, ccz = mc.player.getBlockZ() >> 4;
						Thread t = new Thread(() -> {
							try {
								long t0 = System.nanoTime();
								var found = layer.scan(ccx, ccz, radius, lvl);
								double ms = (System.nanoTime() - t0) / 1e6;
								found.sort((x, y) -> Integer.compare(((dev.extremehorizons.gen.structure.StructureModel) y[3]).blocks,
									((dev.extremehorizons.gen.structure.StructureModel) x[3]).blocks));
								StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "structbench r=%d chunks level %d: %d structures in %.0f ms%n%s", radius, lvl,
									found.size(), ms, layer.stats()));
								for (int i = 0; i < Math.min(list, found.size()); i++) {
									var m = (dev.extremehorizons.gen.structure.StructureModel) found.get(i)[3];
									sb.append(String.format(Locale.ROOT, "%n  %s at %d,%d: %d pieces, %d blocks, box %dx%dx%d y %d..%d, coarsest L%d, voxels", m.name,
										(int) found.get(i)[1] * 16 + 8, (int) found.get(i)[2] * 16 + 8, m.pieces, m.blocks, m.maxX - m.minX + 1, m.maxY - m.minY + 1,
										m.maxZ - m.minZ + 1, m.minY, m.maxY, m.topLevel));
									for (int l = m.minLevel; l <= dev.extremehorizons.gen.structure.StructureModel.MAX_LEVEL; l++) {
										sb.append(" L").append(l).append('=').append(m.voxels(l));
									}
									sb.append(String.format(Locale.ROOT, " | layout %.1f placing %.1f reducing %.1f ms", m.assembleMs, m.placeMs, m.reduceMs));
								}
								result(sb.toString());
							} catch (Throwable e) {
								log("structbench failed: " + e);
								e.printStackTrace();
							} finally {
								done.set(true);
							}
						}, "eh-structbench");
						t.setDaemon(true);
						t.start();
					}
					return done.get();
				};
			}
			case "floatscan" -> mc -> {
				// floating rock in the loaded chunks: columns whose top solid run has an air gap of 8+ under it,
				// grouped into rocks; the biggest ones with their centre, top and underside
				int rd = mc.options.renderDistance().get();
				int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
				int size = (2 * rd + 1) * 16, ox = (pcx - rd) << 4, oz = (pcz - rd) << 4;
				int[] top = new int[size * size], under = new int[size * size];
				var p = new net.minecraft.core.BlockPos.MutableBlockPos();
				for (int dz = -rd; dz <= rd; dz++) {
					for (int dx = -rd; dx <= rd; dx++) {
						var ch = mc.level.getChunkSource().getChunk(pcx + dx, pcz + dz, false);
						if (ch == null) {
							continue;
						}
						for (int z = 0; z < 16; z++) {
							for (int x = 0; x < 16; x++) {
								int wx = ((pcx + dx) << 4) + x, wz = ((pcz + dz) << 4) + z;
								int y = ch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
								int t = y;
								while (y > mc.level.getMinY() && !ch.getBlockState(p.set(wx, y, wz)).isAir()) {
									y--;
								}
								int b = y + 1, g = 0;
								while (y > mc.level.getMinY() && ch.getBlockState(p.set(wx, y, wz)).isAir()) {
									y--;
									g++;
								}
								if (g >= 8 && y > mc.level.getMinY()) {
									int i = (wz - oz) * size + (wx - ox);
									top[i] = t;
									under[i] = b;
								}
							}
						}
					}
				}
				java.util.List<int[]> rocks = new java.util.ArrayList<>();
				int[] q = new int[size * size];
				for (int s0 = 0; s0 < size * size; s0++) {
					if (top[s0] == 0) {
						continue;
					}
					int qn = 0, n = 0, sx = 0, sz = 0, maxT = Integer.MIN_VALUE, minB = Integer.MAX_VALUE;
					q[qn++] = s0;
					top[s0] = -top[s0];
					for (int k = 0; k < qn; k++) {
						int c = q[k], x = c % size, z = c / size;
						n++;
						sx += x;
						sz += z;
						maxT = Math.max(maxT, -top[c]);
						minB = Math.min(minB, under[c]);
						int[] nb = {x > 0 ? c - 1 : -1, x < size - 1 ? c + 1 : -1, z > 0 ? c - size : -1, z < size - 1 ? c + size : -1};
						for (int m : nb) {
							if (m >= 0 && top[m] > 0) {
								top[m] = -top[m];
								q[qn++] = m;
							}
						}
					}
					rocks.add(new int[] {n, ox + sx / n, oz + sz / n, maxT, minB});
				}
				rocks.sort((a1, b1) -> b1[0] - a1[0]);
				StringBuilder out = new StringBuilder("floatscan rocks=" + rocks.size());
				for (int k = 0; k < Math.min(8, rocks.size()); k++) {
					int[] r = rocks.get(k);
					out.append(String.format(java.util.Locale.ROOT, " | %d cols at %d %d top %d under %d", r[0], r[1], r[2], r[3], r[4]));
				}
				result(out.toString());
				return true;
			};
			case "dfat" -> mc -> {
				// dfat <x> <y> <z> <id> [id...]: density functions (wired to this world's noises) at one point
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				int x = Integer.parseInt(a[1]), y = Integer.parseInt(a[2]), z = Integer.parseInt(a[3]);
				StringBuilder out = new StringBuilder("dfat " + x + " " + y + " " + z + ":");
				for (int k = 4; k < a.length; k++) {
					var f = wiredDensity(server, sl, a[k]);
					out.append(" ").append(a[k]).append("=").append(f == null ? "?" : String.format(java.util.Locale.ROOT, "%.3f",
						f.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, y, z))));
				}
				out.append(" | final solid=").append(dev.extremehorizons.gen.SeedContext.create(sl).sampler().solidAt(x, y, z));
				result(out.toString());
				return true;
			};
			case "cavegrid" -> {
				// cavegrid <name> <x0> <z0> <sizeBlocks> <step 2|4> [fn ...]: the world's own final density over a square,
				// every <step> blocks (no chunks generated) -> <name>.cavegrid: ints n, x0, z0, step; per column (z rows) a
				// short surface y and 256 / step air bits (longs) for y = -60 + step * k; then per named density function
				// n*n floats at y 0. For counting caves outside the game (external analysis tools). Runs on 6 threads.
				java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean(), done = new java.util.concurrent.atomic.AtomicBoolean();
				yield mc -> {
					if (started.compareAndSet(false, true)) {
						String name = a[1];
						int x0 = Integer.parseInt(a[2]), z0 = Integer.parseInt(a[3]), st = Integer.parseInt(a[5]), n = Integer.parseInt(a[4]) / st, words = 4 / st;
						var server = mc.getSingleplayerServer();
						var sl = server.getLevel(mc.level.dimension());
						var ctx = dev.extremehorizons.gen.SeedContext.create(sl);
						short[] surf = new short[n * n];
						long[] bits = new long[n * n * words];
						float[][] extra = new float[Math.max(0, a.length - 6)][n * n];
						java.util.concurrent.atomic.AtomicInteger row = new java.util.concurrent.atomic.AtomicInteger(), live = new java.util.concurrent.atomic.AtomicInteger(6);
						long t0 = System.nanoTime();
						Path out = outDirOrNull().resolve(name + ".cavegrid");
						for (int w = 0; w < 6; w++) {
							Thread t = new Thread(() -> {
								try {
									var smp = ctx.sampler();
									var fns = new net.minecraft.world.level.levelgen.DensityFunction[extra.length];
									for (int k = 0; k < fns.length; k++) {
										fns[k] = wiredDensity(server, sl, a[6 + k]);
									}
									for (int j = row.getAndIncrement(); j < n; j = row.getAndIncrement()) {
										for (int i = 0; i < n; i++) {
											int x = x0 + i * st, z = z0 + j * st;
											surf[j * n + i] = (short) smp.surface(x, z, 1);
											for (int k = 0; k < 64 * words; k++) {
												if (!smp.solidAt(x, -60 + st * k, z)) {
													bits[(j * n + i) * words + (k >> 6)] |= 1L << (k & 63);
												}
											}
											for (int k = 0; k < fns.length; k++) {
												extra[k][j * n + i] = fns[k] == null ? Float.NaN
													: (float) fns[k].compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, 0, z));
											}
										}
									}
								} catch (Throwable e) {
									log("cavegrid thread failed: " + e);
								}
								if (live.decrementAndGet() == 0) {
									try (var o = new java.io.DataOutputStream(new java.io.BufferedOutputStream(java.nio.file.Files.newOutputStream(out), 1 << 16))) {
										o.writeInt(n);
										o.writeInt(x0);
										o.writeInt(z0);
										o.writeInt(st);
										for (int c = 0; c < n * n; c++) {
											o.writeShort(surf[c]);
											for (int k = 0; k < words; k++) {
												o.writeLong(bits[c * words + k]);
											}
										}
										for (float[] e : extra) {
											for (float v : e) {
												o.writeFloat(v);
											}
										}
									} catch (java.io.IOException e) {
										log("cavegrid write failed: " + e);
									}
									result(String.format(Locale.ROOT, "cavegrid %s: %d x %d columns in %.1f s", name, n, n, (System.nanoTime() - t0) / 1e9));
									done.set(true);
								}
							}, "eh-cavegrid-" + w);
							t.setDaemon(true);
							t.start();
						}
					}
					return done.get();
				};
			}
			case "farcut" -> mc -> {
				// farcut on|off: real columns at / past the game's far plane give their LOD back (R119); off = before
				dev.extremehorizons.render.VanillaCoverage.debugNoFarCut = a[1].equals("off");
				return true;
			};
			case "snowcheck" -> mc -> {
				// snowcheck <radius>: real columns around the player (loaded chunks, trees and water left out): is there
				// snow on the ground, is it cold enough to snow there (the game's own test, what the prediction asks), and
				// is the biome's predicted top snow - the eight combinations, and the biomes of the ones that disagree
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				int rad = Integer.parseInt(a[1]);
				int px = mc.player.blockPosition().getX(), pz = mc.player.blockPosition().getZ();
				String out = server.submit(() -> {
					int[] n = new int[8];
					java.util.Map<String, Integer> bareInSnowPalette = new java.util.TreeMap<>(), snowNotCold = new java.util.TreeMap<>(), bareButCold = new java.util.TreeMap<>();
					var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
					int sea = sl.getSeaLevel();
					for (int z = pz - rad; z <= pz + rad; z += 2) {
						for (int x = px - rad; x <= px + rad; x += 2) {
							if (!sl.hasChunk(x >> 4, z >> 4)) {
								continue;
							}
							var ch = sl.getChunk(x >> 4, z >> 4);
							int top = ch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
							var st = ch.getBlockState(pos.set(x, top, z));
							boolean snow = st.is(net.minecraft.world.level.block.Blocks.SNOW) || st.is(net.minecraft.world.level.block.Blocks.SNOW_BLOCK)
								|| st.is(net.minecraft.world.level.block.Blocks.POWDER_SNOW);
							if (!snow && !(st.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK) || st.is(net.minecraft.world.level.block.Blocks.DIRT)
								|| st.is(net.minecraft.world.level.block.Blocks.STONE) || st.is(net.minecraft.world.level.block.Blocks.PODZOL)
								|| st.is(net.minecraft.world.level.block.Blocks.COARSE_DIRT) || st.is(net.minecraft.world.level.block.Blocks.GRAVEL)
								|| st.is(net.minecraft.world.level.block.Blocks.SAND))) {
								continue; // a tree, water, ice, a plant, a building
							}
							int airY = st.is(net.minecraft.world.level.block.Blocks.SNOW) ? top : top + 1;
							var biome = sl.getBiome(pos.set(x, airY, z));
							boolean cold = biome.value().coldEnoughToSnow(pos, sea);
							boolean palSnow = dev.extremehorizons.gen.SurfacePalette.of(biome).top == dev.extremehorizons.gen.SurfacePalette.MAT_SNOW;
							n[(snow ? 4 : 0) | (cold ? 2 : 0) | (palSnow ? 1 : 0)]++;
							String name = biome.unwrapKey().map(k -> k.identifier().getPath()).orElse("?");
							if (!snow && palSnow) {
								bareInSnowPalette.merge(name, 1, Integer::sum);
							}
							if (snow && !cold) {
								snowNotCold.merge(name, 1, Integer::sum);
							}
							if (!snow && cold) {
								bareButCold.merge(name, 1, Integer::sum);
							}
						}
					}
					return String.format(Locale.ROOT, "snowcheck: real BARE: not cold %d (palette snow %d), cold %d (palette snow %d) | real SNOW: cold %d (palette snow %d), not cold %d (palette snow %d) | bare in a snow-palette biome %s | snow where not cold %s | bare where cold %s",
						n[0] + n[1], n[1], n[2] + n[3], n[3], n[6] + n[7], n[7], n[4] + n[5], n[5], bareInSnowPalette, snowNotCold, bareButCold);
				}).join();
				result(out);
				return true;
			};
			case "biomecensus" -> mc -> {
				// biomecensus <x0> <z0> <sizeBlocks> <step> <y> [fn min]: which biomes the generator puts at height y over
				// a square (its biome source, no chunks generated) - only where the named density function (at y 0) is
				// at least min, when given. Shares in percent, most common first.
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				int x0 = Integer.parseInt(a[1]), z0 = Integer.parseInt(a[2]), size = Integer.parseInt(a[3]), st = Integer.parseInt(a[4]), y = Integer.parseInt(a[5]);
				var filter = a.length > 7 ? wiredDensity(server, sl, a[6]) : null;
				double fMin = a.length > 7 ? Double.parseDouble(a[7]) : 0;
				var src = sl.getChunkSource().getGenerator().getBiomeSource();
				var sampler = sl.getChunkSource().randomState().sampler();
				java.util.Map<String, Integer> count = new java.util.TreeMap<>();
				int n = 0;
				for (int z = z0; z < z0 + size; z += st) {
					for (int x = x0; x < x0 + size; x += st) {
						if (filter != null && filter.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, 0, z)) < fMin) {
							continue;
						}
						String name = src.getNoiseBiome(x >> 2, y >> 2, z >> 2, sampler).unwrapKey().map(k -> k.identifier().getPath()).orElse("?");
						count.merge(name, 1, Integer::sum);
						n++;
					}
				}
				StringBuilder out = new StringBuilder("biomecensus y " + y + ", " + n + " points:");
				final int total = Math.max(1, n);
				count.entrySet().stream().sorted((p, q) -> q.getValue() - p.getValue()).limit(12)
					.forEach(e -> out.append(String.format(Locale.ROOT, " %s %.1f%%", e.getKey(), 100.0 * e.getValue() / total)));
				result(out.toString());
				return true;
			};
			case "skyscan" -> mc -> {
				// skyscan <x> <z> <radius> <yMax>: is the sky open down to cave level here? Columns (loaded chunks) whose
				// highest block (WORLD_SURFACE) lies at or below yMax, and blocks at or below yMax with sky light 15 / > 0
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				int cx = Integer.parseInt(a[1]), cz = Integer.parseInt(a[2]), rad = Integer.parseInt(a[3]), yMax = Integer.parseInt(a[4]);
				String out = server.submit(() -> {
					int cols = 0, open = 0, full = 0, some = 0, lowest = Integer.MAX_VALUE, lx = 0, lz = 0;
					var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
					for (int z = cz - rad; z <= cz + rad; z++) {
						for (int x = cx - rad; x <= cx + rad; x++) {
							if (!sl.hasChunk(x >> 4, z >> 4)) {
								continue;
							}
							cols++;
							int top = sl.getChunk(x >> 4, z >> 4).getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
							if (top <= yMax) {
								open++;
								if (top < lowest) {
									lowest = top;
									lx = x;
									lz = z;
								}
							}
							for (int y = yMax; y >= sl.getMinY(); y -= 2) {
								int s = sl.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos.set(x, y, z));
								if (s == 15) {
									full++;
								} else if (s > 0) {
									some++;
								}
							}
						}
					}
					return String.format(Locale.ROOT, "skyscan %d columns: %d open to the sky down to y %d (lowest surface %d at %d %d); blocks at or below it (every 2nd y) with sky light 15: %d, 1-14: %d",
						cols, open, yMax, lowest == Integer.MAX_VALUE ? 0 : lowest, lx, lz, full, some);
				}).join();
				result(out);
				return true;
			};
			case "dfgrid" -> mc -> {
				// dfgrid <name> <x0> <z0> <sizeBlocks> <step> <fn> [fn ...]: named density functions (wired to this world's
				// noises) at y 0 over a square -> <name>.dfgrid: ints n, x0, z0, step, count; then n*n floats per function
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				int x0 = Integer.parseInt(a[2]), z0 = Integer.parseInt(a[3]), st = Integer.parseInt(a[5]), n = Integer.parseInt(a[4]) / st;
				try (var o = new java.io.DataOutputStream(new java.io.BufferedOutputStream(java.nio.file.Files.newOutputStream(outDirOrNull().resolve(a[1] + ".dfgrid")), 1 << 16))) {
					o.writeInt(n);
					o.writeInt(x0);
					o.writeInt(z0);
					o.writeInt(st);
					o.writeInt(a.length - 6);
					for (int k = 6; k < a.length; k++) {
						var f = wiredDensity(server, sl, a[k]);
						for (int j = 0; j < n; j++) {
							for (int i = 0; i < n; i++) {
								o.writeFloat(f == null ? Float.NaN
									: (float) f.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x0 + i * st, 0, z0 + j * st)));
							}
						}
					}
					log("dfgrid " + a[1] + " " + n + "x" + n);
				} catch (java.io.IOException e) {
					log("dfgrid failed: " + e);
				}
				return true;
			};
			case "router" -> mc -> {
				// router: which final density this world's generator runs (the first 600 characters of its tree: named
				// functions print their ids), its noise settings' height, and the data packs in use
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				var gen = sl.getChunkSource().getGenerator();
				String fd = "?";
				if (gen instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator ng) {
					var st = ng.generatorSettings().value();
					fd = st.noiseSettings() + " " + String.valueOf(st.noiseRouter().finalDensity());
				}
				result("router " + fd.substring(0, Math.min(600, fd.length())) + " | packs " + server.getPackRepository().getSelectedIds());
				return true;
			};
			case "depthcal" -> mc -> {
				// depthcal <function id> <radius> <samples>: the named density function (wired to this world's noises)
				// at the real terrain surface of random columns and 20/45/80 blocks below it: min / mean / max
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				var rs = sl.getChunkSource().randomState();
				var id = net.minecraft.resources.Identifier.parse(a[1]);
				int rad = Integer.parseInt(a[2]), n = Integer.parseInt(a[3]);
				var reg = server.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.DENSITY_FUNCTION);
				var rawFn = reg.getValue(id);
				if (rawFn == null) {
					log("depthcal: no function " + id);
					return true;
				}
				var df = rawFn.mapAll(new net.minecraft.world.level.levelgen.DensityFunction.Visitor() {
					@Override
					public net.minecraft.world.level.levelgen.DensityFunction apply(net.minecraft.world.level.levelgen.DensityFunction f) {
						return f;
					}

					@Override
					public net.minecraft.world.level.levelgen.DensityFunction.NoiseHolder visitNoise(net.minecraft.world.level.levelgen.DensityFunction.NoiseHolder h) {
						return new net.minecraft.world.level.levelgen.DensityFunction.NoiseHolder(h.noiseData(), rs.getOrCreateNoise(h.noiseData().unwrapKey().orElseThrow()));
					}
				});
				var smp = dev.extremehorizons.gen.SeedContext.create(sl).sampler();
				var rnd = new java.util.Random(42);
				int[] offs = {0, 20, 45, 80};
				double[] mn = {1e9, 1e9, 1e9, 1e9}, mx = {-1e9, -1e9, -1e9, -1e9}, sum = new double[4];
				int px0 = mc.player.blockPosition().getX(), pz0 = mc.player.blockPosition().getZ();
				for (int k = 0; k < n; k++) {
					int x = px0 + rnd.nextInt(2 * rad + 1) - rad, z = pz0 + rnd.nextInt(2 * rad + 1) - rad;
					int top = smp.surface(x, z, 1);
					for (int o = 0; o < 4; o++) {
						double v = df.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, top - offs[o], z));
						mn[o] = Math.min(mn[o], v);
						mx[o] = Math.max(mx[o], v);
						sum[o] += v;
					}
				}
				StringBuilder out = new StringBuilder("depthcal " + id + " over " + n + " columns:");
				for (int o = 0; o < 4; o++) {
					out.append(String.format(java.util.Locale.ROOT, " | %d below: min %.3f mean %.3f max %.3f", offs[o], mn[o], sum[o] / n, mx[o]));
				}
				result(out.toString());
				return true;
			};
			case "slice" -> mc -> {
				// slice <name> <x|z> <half> [x z]: the world's final density along a vertical plane through the player (or
				// x z), y -64..160, one pixel per block: air light, solid dark, below sea level air blue-ish -> <name>.png
				// slice <name> y<level> <half> [x z]: horizontal plane at that y
				String name = a[1], mode = a[2];
				int half = Integer.parseInt(a[3]);
				int cx = a.length > 5 ? Integer.parseInt(a[4]) : mc.player.blockPosition().getX();
				int cz = a.length > 5 ? Integer.parseInt(a[5]) : mc.player.blockPosition().getZ();
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				var smp = dev.extremehorizons.gen.SeedContext.create(sl).sampler();
				boolean flatPlane = mode.startsWith("y");
				int w = 2 * half + 1, h = flatPlane ? 2 * half + 1 : 225;
				var img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
				for (int j = 0; j < h; j++) {
					for (int i = 0; i < w; i++) {
						int x, y, z;
						if (flatPlane) {
							x = cx - half + i;
							z = cz - half + j;
							y = Integer.parseInt(mode.substring(1));
						} else {
							y = 160 - j;
							x = mode.equals("x") ? cx - half + i : cx;
							z = mode.equals("z") ? cz - half + i : cz;
						}
						boolean solid = smp.solidAt(x, y, z);
						int rgb = solid ? (y < 0 ? 0x2A2830 : 0x4A4650) : (y < sl.getSeaLevel() ? 0xC8D8E8 : 0xF4F4F4);
						if (!flatPlane && (y == 0 || y == sl.getSeaLevel())) {
							rgb = solid ? 0x806040 : 0xE0B080;
						}
						img.setRGB(i, j, rgb);
					}
				}
				try {
					javax.imageio.ImageIO.write(img, "png", outDirOrNull().resolve(name + ".png").toFile());
					log("slice " + name + " " + mode + " at " + cx + " " + cz);
				} catch (java.io.IOException e) {
					log("slice failed: " + e);
				}
				return true;
			};
			case "findcavern" -> mc -> {
				// findcavern <radius> [stride]: the column with the tallest run of air between y -60 and 100 (the world's
				// own final density, sampled every 4 blocks; no chunks generated), within radius of the player:
				// teleport into the middle of that run and report the size of what was found
				int rad = Integer.parseInt(a[1]), stride = a.length > 2 ? Integer.parseInt(a[2]) : 32;
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				var ctx = dev.extremehorizons.gen.SeedContext.create(sl);
				// [fn min max]: only columns where that density function (at y 0) is within min..max
				var filter = a.length > 5 ? wiredDensity(mc.getSingleplayerServer(), sl, a[3]) : null;
				double fMin = a.length > 5 ? Double.parseDouble(a[4]) : 0, fMax = a.length > 5 ? Double.parseDouble(a[5]) : 0;
				var smp = ctx.sampler();
				int px0 = mc.player.blockPosition().getX(), pz0 = mc.player.blockPosition().getZ();
				int bestRun = 0, bx = 0, bz = 0, by = 0, cols = 0, cavernCols = 0;
				for (int dz = -rad; dz <= rad; dz += stride) {
					for (int dx = -rad; dx <= rad; dx += stride) {
						int x = px0 + dx, z = pz0 + dz, run = 0, top = 0, longest = 0, longestTop = 0;
						if (filter != null) {
							double fv = filter.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, 0, z));
							if (fv < fMin || fv > fMax) {
								continue;
							}
						}
						boolean roofed = false; // only air with rock above it counts (not the open sky over low ground)
						for (int y = 100; y >= -60; y -= 4) {
							if (!smp.solidAt(x, y, z)) {
								if (run == 0) {
									top = y;
								}
								run += 4;
								if (roofed && run > longest) {
									longest = run;
									longestTop = top;
								}
							} else {
								run = 0;
								roofed = true;
							}
						}
						cols++;
						if (longest >= 40) {
							cavernCols++;
						}
						if (longest > bestRun) {
							bestRun = longest;
							bx = x;
							bz = z;
							by = longestTop - longest / 2;
						}
					}
				}
				result(String.format(java.util.Locale.ROOT, "findcavern %d columns, %.1f%% with 40+ blocks of air in one run, tallest %d at %d %d %d",
					cols, 100.0 * cavernCols / Math.max(1, cols), bestRun, bx, by, bz));
				if (bestRun > 0) {
					serverCommand(mc, String.format(java.util.Locale.ROOT, "tp @s %d.5 %d %d.5", bx, by, bz));
				}
				return true;
			};
			case "tpcave" -> mc -> {
				// tpcave <radius>: the nearest cave air around the player (no sky light, solid floor, 3 blocks of air
				// above, at least 8 blocks below the surface) - stand in it, at eye height
				int rad = Integer.parseInt(a[1]);
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				var c = mc.player.blockPosition();
				int[] best = server.submit(() -> {
					int[] b0 = null;
					long bd = Long.MAX_VALUE;
					var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
					for (int dy = -rad; dy <= rad; dy++) {
						for (int dz = -rad; dz <= rad; dz++) {
							for (int dx = -rad; dx <= rad; dx++) {
								int x = c.getX() + dx, y = c.getY() + dy, z = c.getZ() + dz;
								long d = (long) dx * dx + (long) dy * dy + (long) dz * dz;
								if (d >= bd) {
									continue;
								}
								var ch = sl.getChunk(x >> 4, z >> 4);
								if (!ch.getBlockState(pos.set(x, y - 1, z)).isSolidRender()) {
									continue;
								}
								boolean air = true;
								for (int k = 0; k < 3 && air; k++) {
									air = ch.getBlockState(pos.set(x, y + k, z)).isAir();
								}
								if (!air || sl.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos.set(x, y + 1, z)) > 0
									|| ch.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x & 15, z & 15) < y + 8) {
									continue;
								}
								bd = d;
								b0 = new int[] {x, y, z};
							}
						}
					}
					return b0;
				}).join();
				if (best == null) {
					log("tpcave: no cave air within " + rad);
				} else {
					serverCommand(mc, String.format(java.util.Locale.ROOT, "tp @s %d.5 %d %d.5", best[0], best[1], best[2]));
					log("tpcave at " + best[0] + " " + best[1] + " " + best[2]);
				}
				return true;
			};
			case "scenetest" -> mc -> {
				dev.extremehorizons.compat.iris.IrisDhPath.debugNoSceneTest(a[1].equals("off"));
				return true;
			};
			case "waterfade" -> mc -> {
				dev.extremehorizons.compat.iris.IrisDhPath.debugKeepWaterFade(a[1].equals("keep"));
				return true;
			};
			case "meshhash" -> mc -> {
				// meshhash <file>: hash of every shown node's meshes, compared with (and saved to) out/../<file>.bin
				// next to the results, so a run loading saved LODs can be checked against one that built them
				java.nio.file.Path f = mc.gameDirectory.toPath().resolve("eh-meshhash").resolve(a[1] + ".bin");
				try {
					java.nio.file.Files.createDirectories(f.getParent());
				} catch (java.io.IOException ignored) {
				}
				java.util.Map<Long, Long> prev = null;
				if (java.nio.file.Files.exists(f)) {
					prev = new java.util.HashMap<>();
					try (var in = new java.io.DataInputStream(java.nio.file.Files.newInputStream(f))) {
						int n = in.readInt();
						for (int i = 0; i < n; i++) {
							prev.put(in.readLong(), in.readLong());
						}
					} catch (java.io.IOException e) {
						prev = null;
					}
				}
				java.util.Map<Long, Long> now = new java.util.HashMap<>();
				result("meshhash " + LodManager.get().meshHashForHarness(prev, now));
				if (prev == null) {
					try (var out = new java.io.DataOutputStream(java.nio.file.Files.newOutputStream(f))) {
						out.writeInt(now.size());
						for (var e : now.entrySet()) {
							out.writeLong(e.getKey());
							out.writeLong(e.getValue());
						}
					} catch (java.io.IOException e) {
						log("meshhash: not saved " + e);
					}
				}
				return true;
			};
			case "uikey" -> mc -> {
				// uikey <glfw key code> [shift]: a key press on the open screen (258 Tab, 257 Enter, 32 Space, 262 Right, 263 Left)
				if (mc.screen != null) {
					mc.screen.keyPressed(new net.minecraft.client.input.KeyEvent(Integer.parseInt(a[1]), 0, a.length > 2 ? 1 : 0));
				}
				return true;
			};
			case "uiclick" -> mc -> {
				// uiclick <x> <y> [dragToX]: a left click on the open screen at GUI coordinates (fractions of the screen if
				// they have a dot and are under 1), optionally dragged to dragToX before the release
				if (mc.screen == null) {
					log("uiclick: no screen");
					return true;
				}
				double w = mc.getWindow().getGuiScaledWidth(), h = mc.getWindow().getGuiScaledHeight();
				double x = Double.parseDouble(a[1]), y = Double.parseDouble(a[2]);
				if (a[1].contains(".") && x < 1) {
					x *= w;
				}
				if (a[2].contains(".") && y < 1) {
					y *= h;
				}
				var info = new net.minecraft.client.input.MouseButtonInfo(0, 0);
				mc.screen.mouseMoved(x, y);
				mc.screen.mouseClicked(new net.minecraft.client.input.MouseButtonEvent(x, y, info), false);
				double rx = x;
				if (a.length > 3) {
					rx = Double.parseDouble(a[3]);
					if (a[3].contains(".") && rx < 1) {
						rx *= w;
					}
					mc.screen.mouseDragged(new net.minecraft.client.input.MouseButtonEvent(rx, y, info), rx - x, 0);
				}
				mc.screen.mouseReleased(new net.minecraft.client.input.MouseButtonEvent(rx, y, info));
				log(String.format(java.util.Locale.ROOT, "uiclick %.1f %.1f -> %.1f: screen now %s", x, y, rx, mc.screen == null ? "none" : mc.screen.getClass().getSimpleName()));
				return true;
			};
			case "screen" -> mc -> {
				// screen settings | screen mods | screen none
				try {
					switch (a[1]) {
						case "settings" -> {
							dev.extremehorizons.ui.EhSettingsScreen.openTab = a.length > 2 ? Integer.parseInt(a[2]) : 0;
							mc.setScreen(new dev.extremehorizons.ui.EhSettingsScreen(null));
						}
						case "class" -> mc.setScreen((net.minecraft.client.gui.screens.Screen) Class.forName(a[2])
							.getConstructor(net.minecraft.client.gui.screens.Screen.class).newInstance((Object) null));
						case "mods" -> mc.setScreen((net.minecraft.client.gui.screens.Screen) Class.forName("com.terraformersmc.modmenu.gui.ModsScreen")
							.getConstructor(net.minecraft.client.gui.screens.Screen.class).newInstance((Object) null));
						default -> mc.setScreen(null);
					}
				} catch (ReflectiveOperationException | RuntimeException e) {
					log("screen failed: " + e);
				}
				return true;
			};
			case "gate" -> mc -> {
				dev.extremehorizons.world.PregenBand.debugNoGate = a[1].equals("off");
				return true;
			};
			case "leafscan" -> mc -> {
				// leafscan <radius in L0 nodes>: seed-generated L0 volumes around the player, old and new tree placement:
				// leaf voxels in clusters (leaves + logs, 6-connected) without a single log = floating leaves
				int rad = Integer.parseInt(a[1]);
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				var ctx = dev.extremehorizons.gen.SeedContext.create(sl);
				var mats = dev.extremehorizons.data.MaterialRegistry.get();
				int pnx = mc.player.blockPosition().getX() >> 5, pnz = mc.player.blockPosition().getZ() >> 5;
				StringBuilder out = new StringBuilder("leafscan nodes=" + (2 * rad + 1) * (2 * rad + 1));
				for (boolean old : new boolean[] {true, false}) {
					dev.extremehorizons.gen.SeedNodeGenerator.debugOldTrees = old;
					var vol = new dev.extremehorizons.data.NodeVolume();
					long leaves = 0, floating = 0, clusters = 0, floatingClusters = 0;
					for (int nz = pnz - rad; nz <= pnz + rad; nz++) {
						for (int nx = pnx - rad; nx <= pnx + rad; nx++) {
							dev.extremehorizons.gen.SeedNodeGenerator.generate(ctx, 0, nx, nz, vol);
							int P = dev.extremehorizons.data.NodeVolume.P, H = vol.heightVoxels, n = P * P * H;
							byte[] kind = new byte[n]; // 1 leaf, 2 log
							for (int i = 0; i < n; i++) {
								int m = vol.data[i] & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
								if (m != 0) {
									if ((mats.flagsOf(m) & dev.extremehorizons.data.MaterialRegistry.FLAG_LEAVES) != 0) {
										kind[i] = 1;
									} else if (mats.isLog(m)) {
										kind[i] = 2;
									}
								}
							}
							int[] stack = new int[n];
							boolean[] seen = new boolean[n];
							for (int y = 1; y < H - 1; y++) {
								for (int z = 1; z < P - 1; z++) {
									for (int x = 1; x < P - 1; x++) {
										int i0 = (y * P + z) * P + x;
										if (kind[i0] == 0 || seen[i0]) {
											continue;
										}
										int sp = 0, cl = 0;
										boolean log = false, edge = false;
										stack[sp++] = i0;
										seen[i0] = true;
										while (sp > 0) {
											int i = stack[--sp];
											if (kind[i] == 2) {
												log = true;
											} else {
												cl++;
											}
											int ix = i % P, iz = (i / P) % P, iy = i / (P * P);
											edge |= ix == 0 || iz == 0 || ix == P - 1 || iz == P - 1;
											int[] nb = {ix > 0 ? i - 1 : -1, ix < P - 1 ? i + 1 : -1, iz > 0 ? i - P : -1, iz < P - 1 ? i + P : -1,
												iy > 0 ? i - P * P : -1, iy < H - 1 ? i + P * P : -1};
											for (int j : nb) {
												if (j >= 0 && kind[j] != 0 && !seen[j]) {
													seen[j] = true;
													stack[sp++] = j;
												}
											}
										}
										// a cluster touching the node's border may have its trunk in the next node: not counted
										if (edge) {
											continue;
										}
										clusters++;
										leaves += cl;
										if (!log && cl > 0) {
											floatingClusters++;
											floating += cl;
										}
									}
								}
							}
						}
					}
					out.append(String.format(java.util.Locale.ROOT, " | %s: leaves %d, clusters %d, without a trunk %d (%d leaves, %.1f%%)", old ? "old" : "new",
						leaves, clusters, floatingClusters, floating, 100.0 * floating / Math.max(1, leaves)));
				}
				dev.extremehorizons.gen.SeedNodeGenerator.debugOldTrees = false;
				result(out.toString());
				return true;
			};
			case "oldtrees" -> mc -> {
				dev.extremehorizons.gen.SeedNodeGenerator.debugOldTrees = a[1].equals("on");
				return true;
			};
			case "aerial" -> mc -> {
				dev.extremehorizons.gen.SeedNodeGenerator.debugNoAerial = a[1].equals("off");
				return true;
			};
			case "ingestbench" -> mc -> {
				// every loaded chunk converted without caves (stopping at the cave line) and with them: time per chunk,
				// runs kept, bytes in memory
				int rd = mc.options.renderDistance().get();
				int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
				java.util.List<dev.extremehorizons.ingest.ChunkIngestor.Snapshot> snaps = new java.util.ArrayList<>();
				for (int dz = -rd; dz <= rd; dz++) {
					for (int dx = -rd; dx <= rd; dx++) {
						var ch = mc.level.getChunkSource().getChunk(pcx + dx, pcz + dz, false);
						if (ch != null) {
							snaps.add(dev.extremehorizons.ingest.ChunkIngestor.capture(mc.level, ch));
						}
					}
				}
				StringBuilder out = new StringBuilder("ingestbench chunks=" + snaps.size());
				for (int round = 0; round < 3; round++) {
					for (boolean old : new boolean[] {true, false}) {
						dev.extremehorizons.ingest.ChunkIngestor.debugNoCaves = old;
						long runs = 0, depth = 0, moved = 0;
						long t0 = System.nanoTime();
						for (var sn : snaps) {
							var rc = dev.extremehorizons.ingest.ChunkIngestor.convert(sn);
							for (int c = 0; c < 256; c++) {
								runs += rc.column(c).length / 2;
								depth += c == 0 ? rc.bytes() : 0;
							}
						}
						long t = System.nanoTime() - t0;
						if (round == 2) {
							out.append(String.format(java.util.Locale.ROOT, " | %s %.0f us/chunk runs=%d bytes=%d", old ? "no caves" : "caves",
								t / 1000.0 / Math.max(1, snaps.size()), runs, depth));
						}
					}
				}
				dev.extremehorizons.ingest.ChunkIngestor.debugNoCaves = false;
				// exact generation's estimated sky light against the real engine's, on the same chunks: columns
				// filled solid 8+ blocks higher (a pillar the real data does not have) or lower
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				long[] cmp = server.submit(() -> {
					long hi = 0, lo = 0, oldHi = 0, cols = 0, estNs = 0;
					for (var sn : snaps) {
						var ch = sl.getChunkSource().getChunkNow(sn.cx(), sn.cz());
						if (ch == null) {
							continue;
						}
						var real = dev.extremehorizons.ingest.ChunkIngestor.convert(sn);
						long t0 = System.nanoTime();
						var est = dev.extremehorizons.ingest.ChunkIngestor.convertGenerated(ch);
						estNs += System.nanoTime() - t0;
						dev.extremehorizons.ingest.ChunkIngestor.debugSurfaceCut = true;
						var old = dev.extremehorizons.ingest.ChunkIngestor.convert(sn);
						dev.extremehorizons.ingest.ChunkIngestor.debugSurfaceCut = false;
						for (int c = 0; c < 256; c++) {
							cols++;
							if (est.cut[c] > real.cut[c] + 8) {
								hi++;
							} else if (est.cut[c] < real.cut[c] - 8) {
								lo++;
							}
							if (old.cut[c] > real.cut[c] + 8) {
								oldHi++;
							}
						}
					}
					return new long[] {cols, hi, lo, oldHi, estNs / Math.max(1, cols / 256) / 1000};
				}).join();
				out.append(String.format(java.util.Locale.ROOT, " | estimated light vs real: %d columns, filled higher %d lower %d (old surface cut: higher %d), %d us/chunk",
					cmp[0], cmp[1], cmp[2], cmp[3], cmp[4]));
				result(out.toString());
				return true;
			};
			case "check" -> mc -> {
				log(LodManager.get().checkStats());
				return true;
			};
			case "pregen" -> mc -> {
				log(dev.extremehorizons.world.PregenBand.stats());
				return true;
			};
			case "stats" -> mc -> {
				dev.extremehorizons.render.LodRenderer.shaderStats = a[1].equals("on");
				return true;
			};
			case "fps" -> mc -> {
				// fps <limit>: the frame limiter of normal play (run.ps1 starts the game unlimited)
				int v = Integer.parseInt(a[1]);
				mc.options.framerateLimit().set(v);
				mc.getFramerateLimitTracker().setFramerateLimit(v);
				log("fps limit " + v);
				return true;
			};
			case "glprobe" -> mc -> {
				// glprobe start | glprobe stop <name>: Sodium's GL buffer allocations / deletions with timestamps
				if (a[1].equals("start")) {
					dev.extremehorizons.core.GlProbe.start();
				} else {
					try {
						java.nio.file.Files.writeString(outDirOrNull().resolve((a.length > 2 ? a[2] : "glprobe") + ".csv"),
							dev.extremehorizons.core.GlProbe.stop());
					} catch (java.io.IOException e) {
						log("glprobe dump failed: " + e);
					}
				}
				return true;
			};
			case "stagingcap" -> mc -> {
				// stress test: pretend the upload staging ring has only this many MiB free at most
				dev.extremehorizons.render.LodRenderer.getIfCreated().arena().roomCap = Long.parseLong(a[1]) << 20;
				log("staging room capped at " + a[1] + " MiB");
				return true;
			};
			case "pillarscan" -> mc -> {
				// LOD nodes reaching the build limit, and their sample columns re-sampled: which ones and why
				LodManager m = LodManager.get();
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				var ctx = dev.extremehorizons.gen.SeedContext.create(sl);
				java.util.List<Long> tall = m.tallNodes(8);
				StringBuilder out = new StringBuilder("pillarscan tall nodes=" + tall.size());
				java.util.Map<Integer, Integer> byLevel = new java.util.TreeMap<>();
				for (long k : tall) {
					byLevel.merge(dev.extremehorizons.data.Levels.keyLevel(k), 1, Integer::sum);
				}
				out.append(" by level ").append(byLevel);
				var s = ctx.sampler();
				int shown = 0;
				for (long k : tall) {
					if (shown >= 4) {
						break;
					}
					int l = dev.extremehorizons.data.Levels.keyLevel(k), nx = dev.extremehorizons.data.Levels.keyX(k), nz = dev.extremehorizons.data.Levels.keyZ(k);
					int sp = 1 << l, half = sp >> 1;
					int x0 = nx << dev.extremehorizons.data.Levels.sectionBlockShift(l), z0 = nz << dev.extremehorizons.data.Levels.sectionBlockShift(l);
					s.setSampleSpacing(sp);
					int cols = 0;
					for (int j = 0; j < 34 && cols < 3; j++) {
						for (int i = 0; i < 34 && cols < 3; i++) {
							int wx = x0 + (i - 1) * sp + half, wz = z0 + (j - 1) * sp + half;
							int h = s.surface(wx, wz, Math.max(1, half));
							if (h >= sl.getMaxY() - 8) {
								s.setSampleSpacing(64);
								int hDirect = s.surface(wx, wz, Math.max(1, half));
								var fresh = dev.extremehorizons.gen.SeedContext.create(sl).sampler();
								fresh.setSampleSpacing(64);
								int hFresh = fresh.surface(wx, wz, Math.max(1, half));
								s.setSampleSpacing(sp);
								out.append(String.format(java.util.Locale.ROOT, " | L%d node %d,%d col %d,%d h=%d direct=%d fresh=%d", l, nx, nz, wx, wz, h, hDirect, hFresh));
								cols++;
							}
						}
					}
					if (cols == 0) {
						out.append(String.format(java.util.Locale.ROOT, " | L%d node %d,%d: no tall column now (from real data?)", l, nx, nz));
					}
					shown++;
				}
				result(out.toString());
				return true;
			};
			case "blend" -> mc -> {
				dev.extremehorizons.gen.SeedContext.blendEnabled = a[1].equals("on");
				return true;
			};
			case "hud" -> mc -> {
				mc.options.hideGui = !a[1].equals("on");
				return true;
			};
			case "mcopt" -> mc -> {
				// mcopt ao|cutoutLeaves true|false: a video option that changes how real chunks look (sections rebuilt)
				boolean on = Boolean.parseBoolean(a[2]);
				switch (a[1]) {
					case "ao" -> mc.options.ambientOcclusion().set(on);
					case "cutoutLeaves" -> mc.options.cutoutLeaves().set(on);
					default -> log("mcopt: unknown option " + a[1]);
				}
				mc.levelRenderer.allChanged();
				log("mcopt " + a[1] + " " + on);
				return true;
			};
			case "clouds" -> mc -> {
				mc.options.cloudStatus().set(a[1].equals("on") ? net.minecraft.client.CloudStatus.FANCY : net.minecraft.client.CloudStatus.OFF);
				return true;
			};
			case "fov" -> mc -> {
				// fov <degrees>: the field of view (R144 screenshots)
				mc.options.fov().set(Integer.parseInt(a[1]));
				log("fov " + mc.options.fov().get());
				return true;
			};
			case "packfixoff" -> mc -> {
				// packfixoff <name,name,...|none>: those shaderpack fixes left out at the next "shaders" load (R143 A/B)
				dev.extremehorizons.compat.iris.ShaderPackFixes.disabled = a[1].equals("none") ? java.util.Set.of() : java.util.Set.of(a[1].split(","));
				log("packfixoff " + a[1]);
				return true;
			};
			case "gamma" -> mc -> {
				// gamma <value>: the brightness option (Gamma Utils allows more than 1) - R140 lightmap checks
				mc.options.gamma().set(Double.parseDouble(a[1]));
				log("gamma now " + mc.options.gamma().get());
				return true;
			};
			case "keyclick" -> mc -> {
				// keyclick <binding name>: one press of that binding's key, as a real key press counts it (mods that read
				// consumeClick see it; "key" only holds the key down)
				for (net.minecraft.client.KeyMapping km : mc.options.keyMappings) {
					if (km.getName().equals(a[1])) {
						net.minecraft.client.KeyMapping.click(com.mojang.blaze3d.platform.InputConstants.getKey(km.saveString()));
						log("keyclick " + a[1] + " (" + km.saveString() + ")");
						return true;
					}
				}
				log("keyclick: no binding " + a[1]);
				return true;
			};
			case "packopt" -> mc -> {
				// packopt <pack file> <option> <value | default>: a shaderpack option in its .txt (as the pack's menu
				// saves it); takes effect at the next "shaders" load. The pack file may have spaces (the last two words
				// are the option and its value)
				String packFile = String.join(" ", java.util.Arrays.copyOfRange(a, 1, a.length - 2));
				String[] o = {a[0], packFile, a[a.length - 2], a[a.length - 1]};
				java.nio.file.Path f = mc.gameDirectory.toPath().resolve("shaderpacks").resolve(o[1] + ".txt");
				java.util.Properties p = new java.util.Properties();
				try {
					if (java.nio.file.Files.exists(f)) {
						try (var in = java.nio.file.Files.newBufferedReader(f)) {
							p.load(in);
						}
					}
					if (o[3].equals("default")) {
						p.remove(o[2]);
					} else {
						p.setProperty(o[2], o[3]);
					}
					try (var out = java.nio.file.Files.newBufferedWriter(f)) {
						p.store(out, null);
					}
					log("packopt " + o[2] + "=" + o[3]);
				} catch (java.io.IOException e) {
					log("packopt failed: " + e);
				}
				return true;
			};
			case "shaders" -> mc -> {
				log(dev.extremehorizons.compat.IrisCompat.setPack(raw.substring(raw.indexOf(' ') + 1).trim()));
				return true;
			};
			case "closescreen" -> mc -> {
				// closescreen: whatever screen a mod put up (Axiom's introduction when the game mode changes) goes - never the
				// harness' own input shield (closing it hands the mouse to the test window for a frame)
				if (mc.screen != null && !(mc.screen instanceof InputShield)) {
					log("closing " + mc.screen.getClass().getSimpleName());
					mc.setScreen(null);
				}
				return true;
			};
			case "depthprobe" -> mc -> {
				// depthprobe <label> [dx dy]: the depth at the screen's middle (+ offset in pixels, y up) in the scene's depth
				// texture and in the two LOD depth textures a shaderpack reads (dhDepthTex, dhDepthTex1)
				int dx = a.length > 2 ? Integer.parseInt(a[2]) : 0, dy = a.length > 3 ? Integer.parseInt(a[3]) : 0;
				var main = mc.getMainRenderTarget();
				int x = main.width / 2 + dx, y = main.height / 2 + dy;
				StringBuilder sb = new StringBuilder("depthprobe " + a[1] + " at " + x + "," + y + ":");
				int[] texs = {dev.extremehorizons.render.LodRenderer.glIdOf(main.getDepthTexture()), dev.extremehorizons.compat.iris.IrisDhPath.depthTexture(),
					dev.extremehorizons.compat.iris.IrisDhPath.depthTextureOpaque()};
				String[] names = {"scene", "dhDepthTex", "dhDepthTex1"};
				try (org.lwjgl.system.MemoryStack st = org.lwjgl.system.MemoryStack.stackPush()) {
					java.nio.FloatBuffer fb = st.mallocFloat(1);
					for (int i = 0; i < texs.length; i++) {
						if (texs[i] <= 0) {
							sb.append(' ').append(names[i]).append(" -");
							continue;
						}
						org.lwjgl.opengl.GL45.glGetTextureSubImage(texs[i], 0, x, y, 0, 1, 1, 1, org.lwjgl.opengl.GL11.GL_DEPTH_COMPONENT, org.lwjgl.opengl.GL11.GL_FLOAT, fb);
						sb.append(String.format(Locale.ROOT, " %s %.7f", names[i], fb.get(0)));
					}
				}
				sb.append(String.format(Locale.ROOT, " | dh near %.1f far %.0f, claimed %s", dev.extremehorizons.compat.iris.IrisDhPath.nearPlane(),
					dev.extremehorizons.compat.iris.IrisDhPath.farPlane(), dev.extremehorizons.compat.iris.IrisDhPath.claimed()));
				result(sb.toString());
				return true;
			};
			case "minelight" -> {
				// minelight <seconds> <label> [blocks a second]: mining underground - a 1 x 2 tunnel dug east from where the
				// player stands (the server breaks the blocks, with their particles), the player following it. Every frame
				// the client's sky light at the eye and in the last blocks opened against the server's: a client value
				// above the server's is light that is not there (the hand, the break particles take it)
				double seconds = Double.parseDouble(a[1]);
				String label = a.length > 2 ? a[2] : "";
				double rate = a.length > 3 ? Double.parseDouble(a[3]) : 2.0;
				long[] t0 = {0};
				int[] dug = {0};
				int[] origin = new int[3];
				long[] n = new long[8]; // frames, eye above server, eye >= 8 above, opened above, opened >= 8 above, max diff, block-light above, checks
				java.util.List<String> examples = new java.util.ArrayList<>();
				long[] lastDig = {0};
				boolean inBackground = a.length > 4 && a[4].equals("bg");
				Step dig = mc -> {
					var server = mc.getSingleplayerServer();
					var sl = server.getLevel(mc.level.dimension());
					long now = System.nanoTime();
					if (t0[0] == 0) {
						t0[0] = now;
						var bp = mc.player.blockPosition();
						origin[0] = bp.getX();
						origin[1] = bp.getY();
						origin[2] = bp.getZ();
					}
					double t = (now - t0[0]) / 1e9;
					int want = (int) (t * rate);
					if (want > dug[0]) {
						dug[0]++;
						int x = origin[0] + dug[0], y = origin[1], z = origin[2];
						server.execute(() -> {
							sl.destroyBlock(new net.minecraft.core.BlockPos(x, y, z), false);
							sl.destroyBlock(new net.minecraft.core.BlockPos(x, y + 1, z), false);
						});
						serverCommand(mc, String.format(Locale.ROOT, "tp @s %d.5 %d %d.5", x - 1, y, z));
						lastDig[0] = now;
					}
					var sky = net.minecraft.world.level.LightLayer.SKY;
					var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
					n[0]++;
					var eye = mc.player.getEyePosition();
					pos.set(net.minecraft.util.Mth.floor(eye.x), net.minecraft.util.Mth.floor(eye.y), net.minecraft.util.Mth.floor(eye.z));
					int c = mc.level.getBrightness(sky, pos), sv = sl.getBrightness(sky, pos);
					if (c > sv) {
						n[1]++;
						n[2] += c - sv >= 8 ? 1 : 0;
						n[5] = Math.max(n[5], c - sv);
						if (examples.size() < 6) {
							examples.add(String.format(Locale.ROOT, "eye %d %d %d client %d server %d, %.0f ms after a break", pos.getX(), pos.getY(), pos.getZ(), c, sv,
								(now - lastDig[0]) / 1e6));
						}
					}
					for (int k = 0; k < 4 && dug[0] - k >= 1; k++) {
						for (int dy = 0; dy < 2; dy++) {
							pos.set(origin[0] + dug[0] - k, origin[1] + dy, origin[2]);
							c = mc.level.getBrightness(sky, pos);
							sv = sl.getBrightness(sky, pos);
							n[7]++;
							if (c > sv) {
								n[3]++;
								n[4] += c - sv >= 8 ? 1 : 0;
								n[5] = Math.max(n[5], c - sv);
								if (examples.size() < 6) {
									examples.add(String.format(Locale.ROOT, "opened %d %d %d (%d back) client %d server %d, %.0f ms after a break", pos.getX(), pos.getY(),
										pos.getZ(), k, c, sv, (now - lastDig[0]) / 1e6));
								}
							}
						}
					}
					if (t < seconds) {
						return false;
					}
					result(String.format(Locale.ROOT,
						"minelight %s: %d blocks of tunnel from %d %d %d, %d frames | eye: client sky above the server's in %d frames (%d by 8+) | opened blocks: %d of %d checks (%d by 8+) | largest %d | %s",
						label, dug[0], origin[0], origin[1], origin[2], n[0], n[1], n[2], n[3], n[7], n[4], n[5], String.join("; ", examples))
						+ " | sections meshed for the shadow map so far: " + dev.extremehorizons.core.LodHooks.SHADOW_BUILDS.get());
					return true;
				};
				// [bg]: in the background, while the script goes on (screenshots)
				yield inBackground ? mc -> {
					background.add(dig);
					return true;
				} : dig;
			}
			case "ingestpostpone" -> mc -> {
				// ingestpostpone on|off: every block change pushes a chunk's read 6 s back, as before R108 / the earliest wins
				LodManager.debugIngestPostpone = a[1].equals("on");
				return true;
			};
			case "redstone" -> mc -> {
				// redstone on|off: redstone parts in the LODs (R108) / nothing, as before - before the first world of the run
				dev.extremehorizons.data.MaterialRegistry.debugNoRedstone = a[1].equals("off");
				return true;
			};
			case "watertop" -> mc -> {
				// watertop column|water: a water column's LOD steps aside once its sections are drawn up to the column's
				// highest block (before R105) / up to the water's surface
				dev.extremehorizons.compat.SodiumCompat.debugWaterToColumnTop = a[1].equals("column");
				return true;
			};
			case "watercode" -> mc -> {
				// watercode light|masked: faces beside water lit by the water's surface code as before R102 / not (new meshes only: relod)
				dev.extremehorizons.mesh.GreedyMesher.debugWaterCodeAsLight = a[1].equals("light");
				return true;
			};
			case "shadowmask" -> mc -> {
				// shadowmask on|off: LOD shadow casters kept out of the shadow map where real chunks are in it (R101) / as before
				dev.extremehorizons.compat.iris.IrisDhPath.debugNoShadowMask = a[1].equals("off");
				return true;
			};
			case "scenepull" -> mc -> {
				// scenepull <blocks>: shaderpack path - how far the real scene's depth is pulled towards the camera for the LODs (0: off)
				dev.extremehorizons.compat.iris.IrisDhPath.scenePull = Float.parseFloat(a[1]);
				return true;
			};
			case "shadowfaces" -> mc -> {
				// shadowfaces toward|away: the LOD faces drawn into a shaderpack's shadow map
				dev.extremehorizons.compat.iris.IrisDhPath.debugShadowFaces = a[1].equals("away") ? 1 : 0;
				return true;
			};
			case "thirdperson" -> mc -> {
				// thirdperson back|front|off: the camera of F5
				mc.options.setCameraType(a[1].equals("back") ? net.minecraft.client.CameraType.THIRD_PERSON_BACK
					: a[1].equals("front") ? net.minecraft.client.CameraType.THIRD_PERSON_FRONT : net.minecraft.client.CameraType.FIRST_PERSON);
				log("camera " + mc.options.getCameraType());
				return true;
			};
			case "fullscreen" -> mc -> {
				// what F11 does
				mc.getWindow().toggleFullScreen();
				mc.options.fullscreen().set(mc.getWindow().isFullscreen());
				log("fullscreen -> " + mc.getWindow().isFullscreen());
				return true;
			};
			case "winsize" -> mc -> {
				mc.getWindow().setWindowed(Integer.parseInt(a[1]), Integer.parseInt(a[2]));
				log("window " + a[1] + "x" + a[2]);
				return true;
			};
			case "quit" -> quitStep();
			default -> mc -> {
				log("unknown command: " + raw);
				return true;
			};
		};
	}

	private Step waitStep(double sec) {
		long[] until = {0};
		return mc -> {
			if (until[0] == 0) {
				until[0] = System.nanoTime() + (long) (sec * 1e9);
			}
			return System.nanoTime() >= until[0];
		};
	}

	/** join an existing world (from the title screen) */
	private Step openStep(String id) {
		boolean[] started = {false};
		return mc -> {
			if (started[0]) {
				return true;
			}
			if (mc.level != null || mc.getOverlay() != null || !(mc.screen instanceof TitleScreen)) {
				return false;
			}
			started[0] = true;
			mc.createWorldOpenFlows().openWorld(id, () -> mc.setScreen(new TitleScreen()));
			log("opening world " + id);
			return false;
		};
	}

	/** back to the title screen (save and quit) */
	private StackSampler stackSampler;

	/** samples the stacks of threads whose name starts with a prefix, on its own thread (harness "stacks") */
	private static final class StackSampler {
		private final java.util.concurrent.ConcurrentHashMap<String, Integer> counts = new java.util.concurrent.ConcurrentHashMap<>();
		private volatile boolean running = true;
		private final Thread thread;
		private int samples;

		StackSampler(String prefix, long periodMs) {
			thread = new Thread(() -> {
				while (running) {
					for (var e : Thread.getAllStackTraces().entrySet()) {
						String name = e.getKey().getName();
						if (java.util.Arrays.stream(prefix.split(",")).noneMatch(name::startsWith)) {
							continue;
						}
						StringBuilder sb = new StringBuilder(e.getKey().getName().replaceAll("[- #]*\\d+$", "")).append(' ')
							.append(e.getKey().getState()).append('\n');
						StackTraceElement[] st = e.getValue();
						for (int i = 0; i < Math.min(st.length, 18); i++) {
							sb.append("    ").append(st[i].getClassName()).append('.').append(st[i].getMethodName()).append('\n');
						}
						counts.merge(sb.toString(), 1, Integer::sum);
					}
					samples++;
					try {
						Thread.sleep(periodMs);
					} catch (InterruptedException ex) {
						return;
					}
				}
			}, "EH stack sampler");
			thread.setDaemon(true);
			thread.start();
		}

		String stop() {
			running = false;
			try {
				thread.join(2000);
			} catch (InterruptedException ignored) {
			}
			StringBuilder out = new StringBuilder(samples + " samples\n");
			counts.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue())
				.forEach(e -> out.append(e.getValue()).append(" x ").append(e.getKey()).append('\n'));
			return out.toString();
		}
	}

	private Step leaveStep() {
		boolean[] started = {false};
		return mc -> {
			if (!started[0]) {
				started[0] = true;
				mc.disconnectFromWorld(net.minecraft.client.multiplayer.ClientLevel.DEFAULT_QUIT_MESSAGE);
				log("leaving world");
				return false;
			}
			return mc.level == null && mc.screen instanceof TitleScreen;
		};
	}

	private Step worldStep(String id, long seed, boolean keepLod, @org.jspecify.annotations.Nullable String preset) {
		boolean[] started = {false};
		return mc -> {
			if (started[0]) {
				return true;
			}
			if (mc.level != null || mc.getOverlay() != null) {
				return false;
			}
			if (!(mc.screen instanceof TitleScreen)) {
				return false;
			}
			started[0] = true;
			LevelStorageSource source = mc.getLevelSource();
			if (source.levelExists(id)) {
				try (LevelStorageSource.LevelStorageAccess access = source.createAccess(id)) {
					access.deleteLevel();
					log("deleted old world " + id);
				} catch (IOException e) {
					log("could not delete old world: " + e);
				}
			}
			try {
				// stale LOD data of an older world with the same name
				Path lodData = mc.gameDirectory.toPath().resolve("extremehorizons").resolve("sp_" + id);
				if (!keepLod && Files.isDirectory(lodData)) {
					try (var walk = Files.walk(lodData)) {
						walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
					}
					log("deleted old LOD data of " + id);
				}
			} catch (IOException e) {
				log("could not delete LOD data: " + e);
			}
			LevelSettings settings = new LevelSettings(id, GameType.CREATIVE,
				new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true, WorldDataConfiguration.DEFAULT);
			WorldOptions options = new WorldOptions(seed, true, false);
			java.util.function.Function<net.minecraft.core.HolderLookup.Provider, net.minecraft.world.level.levelgen.WorldDimensions> dims = preset == null
				? WorldPresets::createNormalWorldDimensions
				: regs -> regs.lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_PRESET)
					.getOrThrow(net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.WORLD_PRESET, net.minecraft.resources.Identifier.parse(preset)))
					.value().createWorldDimensions();
			mc.createWorldOpenFlows().createFreshLevel(id, settings, options, dims, new TitleScreen());
			log("creating world " + id + " seed " + seed + (preset != null ? " preset " + preset : ""));
			return false;
		};
	}

	/**
	 * Worlds with experimental settings (Big Globe's world type) ask before loading: "make a backup?" when opened,
	 * "experimental settings" when created. The harness answers itself (no backup, go on) instead of waiting for a
	 * person to click.
	 */
	private Object confirmed;

	private void autoConfirm(Minecraft mc) {
		if (mc.screen == null || mc.screen == confirmed) {
			return; // each prompt answered once (a second answer started the server twice)
		}
		try {
			if (mc.screen instanceof net.minecraft.client.gui.screens.BackupConfirmScreen b) {
				var f = net.minecraft.client.gui.screens.BackupConfirmScreen.class.getDeclaredField("onProceed");
				f.setAccessible(true);
				confirmed = b;
				((net.minecraft.client.gui.screens.BackupConfirmScreen.Listener) f.get(b)).proceed(false, false);
				log("auto-confirmed: " + b.getTitle().getString());
			} else if (mc.screen != null && mc.screen.getClass() == net.minecraft.client.gui.screens.ConfirmScreen.class
				&& mc.screen.getTitle().getString().toLowerCase(Locale.ROOT).contains("experimental")) {
				var f = net.minecraft.client.gui.screens.ConfirmScreen.class.getDeclaredField("callback");
				f.setAccessible(true);
				confirmed = mc.screen;
				((it.unimi.dsi.fastutil.booleans.BooleanConsumer) f.get(mc.screen)).accept(true);
				log("auto-confirmed: " + mc.screen.getTitle().getString());
			}
		} catch (ReflectiveOperationException | RuntimeException e) {
			log("auto-confirm failed: " + e);
		}
	}

	private Step waitWorldStep(double timeoutSec) {
		long[] t0 = {0};
		return mc -> {
			if (t0[0] == 0) {
				t0[0] = System.nanoTime();
			}
			double el = (System.nanoTime() - t0[0]) / 1e9;
			autoConfirm(mc);
			boolean ready = mc.level != null && mc.player != null && (mc.screen == null || mc.screen instanceof InputShield)
				&& mc.levelRenderer.hasRenderedAllSections();
			if (ready || el > timeoutSec) {
				log(String.format(Locale.ROOT, "world ready=%s after %.1f s", ready, el));
				return true;
			}
			return false;
		};
	}

	private Step cmdStep(String command) {
		return mc -> {
			if (mc.getSingleplayerServer() == null || mc.player == null) {
				log("cmd needs a singleplayer world: " + command);
				return true;
			}
			serverCommand(mc, command);
			return true;
		};
	}

	/**
	 * a command as the world's owner, whatever the player may do: the launcher's offline fallback profile (tools/run.ps1)
	 * is not op in worlds made by another profile - every /tp came back "Unknown or incomplete command" (R148)
	 */
	static void serverCommand(Minecraft mc, String command) {
		MinecraftServer server = mc.getSingleplayerServer();
		if (server == null || mc.player == null) {
			if (mc.player != null) {
				mc.player.connection.sendCommand(command);
			}
			return;
		}
		java.util.UUID id = mc.player.getUUID();
		server.execute(() -> {
			ServerPlayer sp = server.getPlayerList().getPlayer(id);
			if (sp != null) {
				server.getCommands().performPrefixedCommand(sp.createCommandSourceStack()
					.withPermission(net.minecraft.server.permissions.LevelBasedPermissionSet.OWNER), command);
			}
		});
	}

	/** nodebench: per level, `per` nodes in a spiral around (px, pz) built on `threads` threads */
	private static java.util.Map<Long, long[]> meshKey(java.util.List<dev.extremehorizons.mesh.SectionMesh> meshes) {
		java.util.Map<Long, long[]> out = new java.util.HashMap<>();
		for (var sm : meshes) {
			int[] q = sm.quads();
			int n = sm.quadCount();
			long[] k = new long[n];
			for (int i = 0; i < n; i++) {
				k[i] = ((long) q[i * 2] << 32) | (q[i * 2 + 1] & 0xFFFFFFFFL);
			}
			java.util.Arrays.sort(k);
			long key = ((long) sm.sectionY() << 8) | sm.kind();
			long[] prev = out.get(key);
			if (prev != null) {
				long[] m = java.util.Arrays.copyOf(prev, prev.length + k.length);
				System.arraycopy(k, 0, m, prev.length, k.length);
				java.util.Arrays.sort(m);
				k = m;
			}
			out.put(key, k);
		}
		return out;
	}

	/** nodecol: padded column (i, j) of a node volume as runs from the top: material name, world y range, sky light */
	private static String columnRuns(dev.extremehorizons.data.NodeVolume vol, int i, int j, int s) {
		var reg = dev.extremehorizons.data.MaterialRegistry.get();
		int P = dev.extremehorizons.data.NodeVolume.PLANE, base = j * dev.extremehorizons.data.NodeVolume.P + i;
		int bottom = vol.worldVoxelBottom();
		StringBuilder sb = new StringBuilder();
		int runTop = -1, runMat = -1, runSky = -1, runs = 0;
		for (int py = vol.heightVoxels - 1; py >= -1; py--) {
			int v = py < 0 ? -1 : vol.data[base + py * P];
			int mat = py < 0 ? -2 : v & dev.extremehorizons.data.Voxel.MATERIAL_MASK;
			int sky = py < 0 ? -2 : mat == 0 ? dev.extremehorizons.data.Voxel.sky(v) : 0;
			if (mat != runMat || sky != runSky) {
				if (runMat >= 0 && !(runMat == 0 && runSky == 15 && runs == 0)) {
					String name = runMat == 0 ? "air" : String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(reg.stateOf(runMat).getBlock()).getPath());
					sb.append(name).append(runMat == 0 ? "(sky " + runSky + ")" : "").append(' ').append((bottom + py + 1) * s).append("..").append((bottom + runTop) * s + s - 1).append(" | ");
				}
				if (runMat >= 0) {
					runs++;
				}
				runTop = py;
				runMat = mat;
				runSky = sky;
			}
		}
		return sb.length() == 0 ? "(all open sky)" : sb.toString();
	}

	private static String realCheck(LodManager m, int rad, int[] levels, int px, int pz) {
		StringBuilder sb = new StringBuilder("realcheck:");
		var vol = new dev.extremehorizons.data.NodeVolume();
		var mesher = new dev.extremehorizons.mesh.GreedyMesher();
		for (int level : levels) {
			int size = dev.extremehorizons.data.Levels.sectionBlocks(level);
			int cx = Math.floorDiv(px, size), cz = Math.floorDiv(pz, size);
			int covered = 0, sameMain = 0, tried = 0;
			long tReal = 0, tGen = 0;
			StringBuilder diffs = new StringBuilder();
			for (int dz = -rad; dz <= rad; dz++) {
				for (int dx = -rad; dx <= rad; dx++) {
					tried++;
					long t0 = System.nanoTime();
					var both = m.realCheck(level, cx + dx, cz + dz, vol, mesher);
					if (both == null) {
						continue;
					}
					covered++;
					long t1 = System.nanoTime();
					// the real-only build ran first, then the generated one: time them apart
					var kr = meshKey(both.get(0));
					var kg = meshKey(both.get(1));
					boolean eq = true;
					java.util.Set<Long> keys = new java.util.TreeSet<>(kr.keySet());
					keys.addAll(kg.keySet());
					StringBuilder d = new StringBuilder();
					for (long k : keys) {
						if ((k & 255) != dev.extremehorizons.mesh.SectionMesh.KIND_MAIN) {
							continue; // cave meshes: the real-only build has the real caves at full height
						}
						long[] x = kr.get(k), y = kg.get(k);
						if (x == null || y == null || !java.util.Arrays.equals(x, y)) {
							eq = false;
							d.append(String.format(Locale.ROOT, " sy %d real %d gen %d", k >> 8, x == null ? -1 : x.length, y == null ? -1 : y.length));
							long[] only = y != null && x == null ? y : x != null && y == null ? x : null;
							if (only != null) {
								java.util.Map<String, Integer> hist = new java.util.TreeMap<>();
								for (long v : only) {
									int w0 = (int) (v >> 32), w1 = (int) v;
									var st = dev.extremehorizons.data.MaterialRegistry.get().stateOf(w1 & dev.extremehorizons.data.Voxel.MATERIAL_MASK);
									hist.merge((st == null ? "?" : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath()) + "/f" + ((w0 >> 25) & 7)
										+ "/y" + ((w0 >> 5) & 31), 1, Integer::sum);
								}
								d.append(' ').append(hist.entrySet().stream().sorted((p1, p2) -> p2.getValue() - p1.getValue()).limit(6)
									.map(e2 -> e2.getKey() + "=" + e2.getValue()).collect(java.util.stream.Collectors.joining(",")));
							}
							d.append(';');
						}
					}
					tReal += t1 - t0;
					if (eq) {
						sameMain++;
					} else if (diffs.length() < 1500) {
						diffs.append(String.format(Locale.ROOT, "%n    L%d %d,%d:%s", level, cx + dx, cz + dz, d));
					}
				}
			}
			sb.append(String.format(Locale.ROOT, "%n  L%d: %d of %d nodes covered by real chunks, %d with the same surface meshes, %.1f ms a pair%s", level, covered, tried,
				sameMain, covered == 0 ? 0 : tReal / 1e6 / covered, diffs));
		}
		return sb.toString();
	}

	private static String meshCheck(LodManager m, int per, int[] levels, int px, int pz) {
		StringBuilder sb = new StringBuilder("meshcheck:");
		var vol = new dev.extremehorizons.data.NodeVolume();
		var mesher = new dev.extremehorizons.mesh.GreedyMesher();
		var cfg = dev.extremehorizons.core.EhConfig.get();
		for (int level : levels) {
			int size = dev.extremehorizons.data.Levels.sectionBlocks(level);
			int cx = Math.floorDiv(px, size), cz = Math.floorDiv(pz, size);
			int nodes = 0, same = 0;
			long tFast = 0, tSlow = 0, quads = 0;
			StringBuilder diffs = new StringBuilder();
			for (int r = 0; nodes < per; r++) {
				for (int dz = -r; dz <= r && nodes < per; dz++) {
					for (int dx = -r; dx <= r && nodes < per; dx++) {
						if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
							continue;
						}
						nodes++;
						var meshes = new java.util.ArrayList<java.util.List<dev.extremehorizons.mesh.SectionMesh>>();
						for (int pass = 0; pass < 2; pass++) {
							boolean fast = pass == 0;
							long t0 = System.nanoTime();
							meshes.add(m.benchMeshesWith(level, cx + dx, cz + dz, vol, mesher, fast));
							long t = System.nanoTime() - t0;
							if (fast) {
								tFast += t;
							} else {
								tSlow += t;
							}
						}
						var f = meshes.get(0);
						var s = meshes.get(1);
						boolean eq = f.size() == s.size();
						for (int i = 0; eq && i < f.size(); i++) {
							var a1 = f.get(i);
							var b1 = s.get(i);
							eq = a1.sectionY() == b1.sectionY() && a1.kind() == b1.kind() && a1.quadCount() == b1.quadCount()
								&& java.util.Arrays.equals(a1.quads(), 0, a1.quadCount() * 2, b1.quads(), 0, b1.quadCount() * 2)
								&& java.util.Arrays.equals(a1.counts(), b1.counts());
						}
						for (var sm : f) {
							quads += sm.quadCount();
						}
						if (eq) {
							same++;
						} else if (diffs.length() < 800) {
							diffs.append(String.format(Locale.ROOT, "%n    L%d %d,%d: fast %d meshes, every voxel %d", level, cx + dx, cz + dz, f.size(), s.size()));
							for (int i = 0; i < Math.min(f.size(), s.size()); i++) {
								var a1 = f.get(i);
								var b1 = s.get(i);
								if (a1.quadCount() != b1.quadCount() || !java.util.Arrays.equals(a1.counts(), b1.counts())) {
									diffs.append(String.format(Locale.ROOT, " [sy %d kind %d: %s vs %s]", a1.sectionY(), a1.kind(), java.util.Arrays.toString(a1.counts()),
										java.util.Arrays.toString(b1.counts())));
								}
							}
						}
					}
				}
			}
			sb.append(String.format(Locale.ROOT, "%n  L%d: %d of %d nodes identical, build+mesh fast %.1f ms, every voxel %.1f ms, %d quads a node%s", level, same, nodes,
				tFast / 1e6 / nodes, tSlow / 1e6 / nodes, quads / nodes, diffs));
		}
		cfg.fastMesh = true;
		return sb.toString();
	}

	/** the band and full meshes differ only by downward faces in the world's lowest voxel row (only the full one has them) */
	private static boolean floorOnly(java.util.Map<Long, long[]> band, java.util.Map<Long, long[]> full, int level) {
		var lvl = net.minecraft.client.Minecraft.getInstance().level;
		if (lvl == null) {
			return false;
		}
		int minY = lvl.getMinY();
		int floorSy = dev.extremehorizons.data.Levels.minSectionY(level, minY);
		int vox = 1 << level;
		int floorRow = Math.floorDiv(minY - floorSy * dev.extremehorizons.data.Levels.sectionBlocks(level), vox);
		java.util.Set<Long> keys = new java.util.HashSet<>(band.keySet());
		keys.addAll(full.keySet());
		for (long k : keys) {
			long[] x = band.get(k), y = full.get(k);
			if (x != null && y != null && java.util.Arrays.equals(x, y)) {
				continue;
			}
			java.util.Set<Long> sb = new java.util.HashSet<>();
			if (x != null) {
				for (long v : x) {
					sb.add(v);
				}
			}
			java.util.Set<Long> sf = new java.util.HashSet<>();
			if (y != null) {
				for (long v : y) {
					sf.add(v);
				}
			}
			for (long v : sb) {
				if (!sf.contains(v)) {
					return false; // something only the band build has
				}
			}
			for (long v : sf) {
				if (sb.contains(v)) {
					continue;
				}
				int w0 = (int) (v >> 32);
				if ((k >> 8) != floorSy || ((w0 >> 25) & 7) != 2 || ((w0 >> 5) & 31) != floorRow) {
					return false;
				}
			}
		}
		return true;
	}

	private static String bandCheck(LodManager m, int per, int[] levels, int px, int pz) {
		StringBuilder sb = new StringBuilder("bandcheck:");
		var vol = new dev.extremehorizons.data.NodeVolume();
		var mesher = new dev.extremehorizons.mesh.GreedyMesher();
		for (int level : levels) {
			int size = dev.extremehorizons.data.Levels.sectionBlocks(level);
			int cx = Math.floorDiv(px, size), cz = Math.floorDiv(pz, size);
			int nodes = 0, same = 0, retried = 0, floorDiff = 0;
			long tBand = 0, tFull = 0, quadsBand = 0;
			StringBuilder diffs = new StringBuilder();
			for (int r = 0; nodes < per; r++) {
				for (int dz = -r; dz <= r && nodes < per; dz++) {
					for (int dx = -r; dx <= r && nodes < per; dx++) {
						if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
							continue;
						}
						nodes++;
						long before = m.bandRetries.get();
						long a = System.nanoTime();
						var band = m.benchMeshes(level, cx + dx, cz + dz, vol, mesher, true);
						long b = System.nanoTime();
						var full = m.benchMeshes(level, cx + dx, cz + dz, vol, mesher, false);
						long c = System.nanoTime();
						tBand += b - a;
						tFull += c - b;
						if (m.bandRetries.get() != before) {
							retried++;
						}
						var kb = meshKey(band);
						var kf = meshKey(full);
						boolean eq = kb.keySet().equals(kf.keySet());
						for (var e : kb.entrySet()) {
							quadsBand += e.getValue().length;
							if (eq && !java.util.Arrays.equals(e.getValue(), kf.get(e.getKey()))) {
								eq = false;
							}
						}
						if (!eq && floorOnly(kb, kf, level)) {
							floorDiff++; // only the world's underside (downward faces of the lowest rock, never seen)
							eq = true;
						}
						if (eq) {
							same++;
						} else if (diffs.length() < 3000) {
							java.util.Set<Long> all = new java.util.TreeSet<>(kb.keySet());
							all.addAll(kf.keySet());
							diffs.append(String.format(Locale.ROOT, "%n    L%d %d,%d:", level, cx + dx, cz + dz));
							for (long k : all) {
								long[] x = kb.get(k), y = kf.get(k);
								if (x == null || y == null || !java.util.Arrays.equals(x, y)) {
									diffs.append(String.format(Locale.ROOT, " sy %d kind %d band %d full %d;", k >> 8, k & 255, x == null ? -1 : x.length, y == null ? -1 : y.length));
									// the quads only one of them has: by face, voxel y, material
									java.util.Set<Long> sx = new java.util.HashSet<>(), sf = new java.util.HashSet<>();
									if (x != null) {
										for (long v : x) {
											sx.add(v);
										}
									}
									if (y != null) {
										for (long v : y) {
											sf.add(v);
										}
									}
									for (int side = 0; side < 2; side++) {
										java.util.Set<Long> mine = side == 0 ? sf : sx, other = side == 0 ? sx : sf;
										java.util.Map<String, Integer> hist = new java.util.TreeMap<>();
										int yLo = 99, yHi = -1, cnt = 0;
										for (long v : mine) {
											if (other.contains(v)) {
												continue;
											}
											cnt++;
											int w0 = (int) (v >> 32), w1 = (int) v;
											int vy = (w0 >> 5) & 31, face = (w0 >> 25) & 7;
											yLo = Math.min(yLo, vy);
											yHi = Math.max(yHi, vy);
											var st = dev.extremehorizons.data.MaterialRegistry.get().stateOf(w1 & dev.extremehorizons.data.Voxel.MATERIAL_MASK);
											String nm = (st == null ? "?" : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath()) + "/f" + face;
											hist.merge(nm, 1, Integer::sum);
										}
										if (cnt > 0) {
											diffs.append(String.format(Locale.ROOT, " %s-only %d (y %d..%d) %s;", side == 0 ? "full" : "band", cnt, yLo, yHi,
												hist.entrySet().stream().sorted((p1, p2) -> p2.getValue() - p1.getValue()).limit(4).map(e2 -> e2.getKey() + "=" + e2.getValue())
													.collect(java.util.stream.Collectors.joining(","))));
										}
									}
								}
							}
						}
					}
				}
			}
			sb.append(String.format(Locale.ROOT, "%n  L%d: %d of %d nodes identical (%d of them but the world's underside), %d band retries, band %.1f ms a node, full %.1f ms a node, %d quads a node%s",
				level, same, nodes, floorDiff, retried, tBand / 1e6 / nodes, tFull / 1e6 / nodes, quadsBand / nodes, diffs));
		}
		return sb.toString();
	}

	private static String nodeBench(LodManager m, int per, int[] levels, int threads, int px, int pz) {
		StringBuilder sb = new StringBuilder("nodebench (" + threads + " threads, " + per + " nodes per level):");
		for (int level : levels) {
			int size = dev.extremehorizons.data.Levels.sectionBlocks(level);
			int cx = Math.floorDiv(px, size), cz = Math.floorDiv(pz, size);
			// spiral order: ring by ring around the centre node
			java.util.List<int[]> nodes = new java.util.ArrayList<>();
			for (int r = 0; nodes.size() < per; r++) {
				for (int dz = -r; dz <= r && nodes.size() < per; dz++) {
					for (int dx = -r; dx <= r && nodes.size() < per; dx++) {
						if (Math.max(Math.abs(dx), Math.abs(dz)) == r) {
							nodes.add(new int[] {cx + dx, cz + dz});
						}
					}
				}
			}
			dev.extremehorizons.core.BuildPhases.reset();
			java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
			java.util.concurrent.atomic.AtomicLong quads = new java.util.concurrent.atomic.AtomicLong(), busy = new java.util.concurrent.atomic.AtomicLong(),
				evals = new java.util.concurrent.atomic.AtomicLong();
			long t0 = System.nanoTime();
			Thread[] ts = new Thread[threads];
			for (int t = 0; t < threads; t++) {
				ts[t] = new Thread(() -> {
					var vol = new dev.extremehorizons.data.NodeVolume();
					var mesher = new dev.extremehorizons.mesh.GreedyMesher();
					var sc = m.seedContext() == null ? null : m.seedContext().sampler();
					long e0 = sc == null ? 0 : sc.densityEvals;
					int k;
					while ((k = next.getAndIncrement()) < nodes.size()) {
						long a = System.nanoTime();
						quads.addAndGet(m.benchBuild(level, nodes.get(k)[0], nodes.get(k)[1], vol, mesher));
						busy.addAndGet(System.nanoTime() - a);
					}
					if (sc != null) {
						evals.addAndGet(sc.densityEvals - e0);
					}
				}, "EH nodebench " + t);
				ts[t].setPriority(Thread.MIN_PRIORITY);
				ts[t].start();
			}
			for (Thread t : ts) {
				try {
					t.join();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			double wall = (System.nanoTime() - t0) / 1e9;
			sb.append(String.format(Locale.ROOT, "%n  L%d: %d nodes in %.2f s = %.0f nodes/s, %.1f ms a node (thread time), %d quads a node, %.1f density evals a column;", level, nodes.size(), wall,
				nodes.size() / wall, busy.get() / 1e6 / nodes.size(), quads.get() / nodes.size(), evals.get() / (double) nodes.size() / (34 * 34))).append(dev.extremehorizons.core.BuildPhases.report(nodes.size()));
		}
		return sb.toString();
	}

	private Step waitLodStep(double timeoutSec, String label) {
		long[] t0 = {0};
		int[] idleTicks = {0};
		return mc -> {
			if (t0[0] == 0) {
				t0[0] = System.nanoTime();
			}
			double el = (System.nanoTime() - t0[0]) / 1e9;
			LodManager m = LodManager.get();
			boolean idle = m != null && m.isIdle();
			idleTicks[0] = idle ? idleTicks[0] + 1 : 0;
			if (idleTicks[0] >= 10 || el > timeoutSec) {
				String stats = m == null ? "no lod world" : m.statsLine();
				result(String.format(Locale.ROOT, "waitlod %s idle=%s %.2f s | %s", label, idleTicks[0] >= 10, el - (idleTicks[0] >= 10 ? 0.5 : 0), stats));
				return true;
			}
			return false;
		};
	}

	/** the zoomed view's finer nodes are all uploaded */
	private Step waitZoomStep(double timeoutSec, String label) {
		long[] t0 = {0};
		double[] nextLog = {0};
		return mc -> {
			if (t0[0] == 0) {
				t0[0] = System.nanoTime();
			}
			double el = (System.nanoTime() - t0[0]) / 1e9;
			LodManager m = LodManager.get();
			// not before the zoom is on (its first plan comes a frame or two after the factor changes)
			boolean ready = m != null && m.zoomReady() && (m.zoomOn() || el > 3);
			if (m != null && el >= nextLog[0]) {
				// the zoom's timeline, 4 times a second
				log(String.format(Locale.ROOT, "zoom t=%.2f %s", el, m.zoomProgress()));
				nextLog[0] = el + 0.25;
			}
			if (ready || el > timeoutSec) {
				result(String.format(Locale.ROOT, "waitzoom %s ready=%s %.2f s | %s", label, ready, el, m == null ? "no lod world" : m.zoomStats()));
				return true;
			}
			return false;
		};
	}

	/** exact generation finished around the camera and the LOD rebuilt from it */
	private Step waitExactStep(double timeoutSec, String label) {
		long[] t0 = {0};
		int[] idleTicks = {0};
		return mc -> {
			if (t0[0] == 0) {
				t0[0] = System.nanoTime();
			}
			double el = (System.nanoTime() - t0[0]) / 1e9;
			LodManager m = LodManager.get();
			boolean idle = m != null && m.exactIdle() && m.isIdle();
			idleTicks[0] = idle ? idleTicks[0] + 1 : 0;
			if (idleTicks[0] >= 20 || el > timeoutSec) {
				String stats = m == null ? "no lod world" : m.exactStats() + " | " + m.statsLine();
				result(String.format(Locale.ROOT, "waitexact %s idle=%s %.2f s | %s", label, idleTicks[0] >= 20, el - (idleTicks[0] >= 20 ? 1.0 : 0), stats));
				return true;
			}
			return false;
		};
	}

	private Step shotStep(String name) {
		boolean[] requested = {false};
		boolean[] done = {false};
		return mc -> {
			if (!requested[0]) {
				requested[0] = true;
				Path file = out.resolve(name + ".png");
				Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> {
					try (NativeImage img = image) {
						img.writeToFile(file);
						log("screenshot " + file.getFileName());
					} catch (IOException e) {
						log("screenshot failed " + e);
					}
					done[0] = true;
				});
				return false;
			}
			return done[0];
		};
	}

	/** burst n name: n screenshots in a row, one per step call (name_00.png ...): flicker between consecutive frames */
	private static final java.util.concurrent.ExecutorService BURST_WRITER = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
		Thread t = new Thread(r, "eh-burst-png");
		t.setDaemon(true);
		return t;
	});

	private Step burstStep(int n, String name) {
		int[] taken = {0};
		int[] done = {0};
		long[] lastFrame = {-1};
		return mc -> {
			if (taken[0] < n) {
				// one shot per rendered frame (steps can run more often than frames)
				long f = dev.extremehorizons.core.FramePacer.frame();
				if (f == lastFrame[0]) {
					return false;
				}
				lastFrame[0] = f;
				int i = taken[0]++;
				Path file = out.resolve(String.format(Locale.ROOT, "%s_%02d.png", name, i));
				// the PNG is written off the render thread: encoding a 1440p frame took ~0.5 s, so a "burst" was one frame
				// every half second (a turning camera jumped 10 degrees between shots)
				Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> BURST_WRITER.execute(() -> {
					try (NativeImage img = image) {
						img.writeToFile(file);
					} catch (IOException e) {
						log("burst screenshot failed " + e);
					}
					synchronized (done) {
						done[0]++;
					}
				}));
				return false;
			}
			int d;
			synchronized (done) {
				d = done[0];
			}
			if (d >= n) {
				log("burst " + name + ": " + n + " frames");
				return true;
			}
			return false;
		};
	}

	/** fly a circle of the given radius (blocks) at speed (blocks/s), looking along it; starts on the circle */
	private Step flyCircleStep(double radius, double speed, double sec) {
		long[] t0 = {0};
		double[] centre = new double[3];
		return mc -> {
			if (mc.player == null) {
				return true;
			}
			if (t0[0] == 0) {
				t0[0] = System.nanoTime();
				centre[0] = mc.player.getX() - radius;
				centre[1] = mc.player.getY();
				centre[2] = mc.player.getZ();
			}
			double el = (System.nanoTime() - t0[0]) / 1e9;
			double th = speed * Math.min(el, sec) / radius;
			mc.player.setDeltaMovement(0, 0, 0);
			mc.player.setPos(centre[0] + Math.cos(th) * radius, centre[1], centre[2] + Math.sin(th) * radius);
			float yaw = (float) Math.toDegrees(Math.atan2(Math.sin(th), Math.cos(th)));
			mc.player.setYRot(yaw);
			mc.player.setYHeadRot(yaw);
			return el >= sec;
		};
	}

	/**
	 * real chunks back after fast flight: once a second, the client's loaded chunks inside the view distance, the
	 * server's tick time / pending chunk tasks / loaded chunks and the LOD's backlog; done when every chunk is there
	 */
	private Step waitRealStep(double timeoutSec, String label, double minSec) {
		long[] t0 = {0, 0};
		return mc -> {
			long now = System.nanoTime();
			if (t0[0] == 0) {
				t0[0] = now;
			}
			double el = (now - t0[0]) / 1e9;
			int rd = mc.options.renderDistance().get();
			int r = rd - 1;
			int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
			int total = 0, loaded = 0;
			for (int dz = -r; dz <= r; dz++) {
				for (int dx = -r; dx <= r; dx++) {
					if (dx * dx + dz * dz > r * r) {
						continue;
					}
					total++;
					if (mc.level.getChunkSource().getChunk(pcx + dx, pcz + dz, false) != null) {
						loaded++;
					}
				}
			}
			boolean all = loaded == total && el >= minSec;
			if (all || el > timeoutSec || now - t0[1] > 1_000_000_000L) {
				t0[1] = now;
				var server = mc.getSingleplayerServer();
				var sl = server.getLevel(mc.level.dimension());
				LodManager m = LodManager.get();
				// the chunk sending rate the client asks for (vanilla: from how long it took to handle the last batches)
				float desired = -1;
				try {
					var f = mc.getConnection().getClass().getDeclaredField("chunkBatchSizeCalculator");
					f.setAccessible(true);
					desired = ((net.minecraft.client.multiplayer.ChunkBatchSizeCalculator) f.get(mc.getConnection())).getDesiredChunksPerTick();
				} catch (ReflectiveOperationException | RuntimeException ignored) {
				}
				String line = String.format(Locale.ROOT, "%s %.1f s: client %d/%d (asks %.2f/tick) | server tick %.1f ms, pending %d, loaded %d | %s | %s", label, el, loaded, total,
					desired, server.getCurrentSmoothedTickTime(), sl.getChunkSource().getPendingTasksCount(), sl.getChunkSource().getLoadedChunksCount(),
					m == null ? "-" : m.loadLine(), dev.extremehorizons.world.PregenBand.stats());
				if (all || el > timeoutSec) {
					result("waitreal " + (all ? "" : "TIMEOUT ") + line);
					return true;
				}
				log(line);
			}
			return false;
		};
	}

	private volatile boolean chunkWatchOn;
	private it.unimi.dsi.fastutil.longs.LongOpenHashSet chunkWatchSeen;
	/** server-side census of the chunks within the view: per persisted status (index = status index + 1, 0 = no holder) */
	private final java.util.concurrent.atomic.AtomicLongArray chunkCensus = new java.util.concurrent.atomic.AtomicLongArray(32);
	private final java.util.concurrent.atomic.AtomicInteger chunkCensusRuns = new java.util.concurrent.atomic.AtomicInteger();
	private long chunkCensusLast;
	private long chunkWatchStart;
	/** samples, missing chunks within 4 / 8 / rd-1, chunks ahead loaded (sum), server tick ms (sum, max), frames */
	private final double[] chunkWatch = new double[16];

	/**
	 * chunkwatch start | stop <name>: are the real chunks keeping up? Every 100 ms: the client chunks missing within 4,
	 * 8 and render distance - 1 of the player, how far ahead along the way it moves they are all there (blocks), the
	 * server's tick time
	 */
	private volatile boolean detailWatchOn;
	private final double[] detailWatch = new double[LodManager.DETAIL_BANDS.length * 4 + 1];
	private final StringBuilder detailSeries = new StringBuilder();
	/** the direction tpview chose (lookview turns from it) */
	private volatile float lastViewYaw;

	/**
	 * detailwatch start | stop [name]: how far the drawn LODs are from their final detail while it runs (sampled every
	 * 250 ms): per distance band the share of the area at the final level and the mean number of levels too coarse,
	 * plus a once-a-second series for the nearest band
	 */
	private Step detailWatchStep(String what, String name) {
		int nb = LodManager.DETAIL_BANDS.length;
		if (what.equals("start")) {
			return mc -> {
				java.util.Arrays.fill(detailWatch, 0);
				detailSeries.setLength(0);
				detailWatchOn = true;
				long[] last = {0, 0};
				long t0 = System.nanoTime();
				background.add(m2 -> {
					if (!detailWatchOn) {
						return true;
					}
					long now = System.nanoTime();
					LodManager m = LodManager.get();
					if (m2.player == null || m == null || now - last[0] < 250_000_000L) {
						return false;
					}
					last[0] = now;
					var cam = m2.gameRenderer.getMainCamera().position();
					double[] s = m.detailSample(cam.x, cam.z);
					// per sample shares, averaged (summed areas let one huge coarse node near the camera outweigh everything)
					for (int bnd = 0; bnd < nb; bnd++) {
						double ar = s[bnd * 4];
						if (ar > 0) {
							detailWatch[bnd * 4] += 1;
							detailWatch[bnd * 4 + 1] += s[bnd * 4 + 1] / ar;
							detailWatch[bnd * 4 + 2] += s[bnd * 4 + 2] / ar;
						}
					}
					detailWatch[(nb - 1) * 4 + 3] += s[(nb - 1) * 4 + 3];
					detailWatch[nb * 4]++;
					if (now - last[1] >= 1_000_000_000L) {
						last[1] = now;
						double a = Math.max(1, s[0]);
						detailSeries.append(String.format(Locale.ROOT, " %.0fs:%.0f%%/%.2f", (now - t0) / 1e9, 100 * s[1] / a, s[2] / a));
					}
					return false;
				});
				return true;
			};
		}
		return mc -> {
			detailWatchOn = false;
			StringBuilder sb = new StringBuilder("detailwatch " + name + " samples=" + (int) detailWatch[nb * 4] + ":");
			for (int b = 0; b < nb; b++) {
				double a = Math.max(1, detailWatch[b * 4]);
				int hi = LodManager.DETAIL_BANDS[b], lo = b == 0 ? 0 : LodManager.DETAIL_BANDS[b - 1];
				sb.append(String.format(Locale.ROOT, " | %s..%s: %.1f%% final, %.2f levels too coarse", lo, hi == Integer.MAX_VALUE ? "max" : String.valueOf(hi),
					100 * detailWatch[b * 4 + 1] / a, detailWatch[b * 4 + 2] / a));
			}
			double samples = Math.max(1, detailWatch[nb * 4]);
			sb.append(String.format(Locale.ROOT, " | undrawn %.2f Mblock2 avg", detailWatch[(nb - 1) * 4 + 3] / samples / 1e6));
			log("detail series (nearest band: % final / levels too coarse):" + detailSeries);
			result(sb.toString());
			return true;
		};
	}

	private Step chunkWatchStep(String what, String name) {
		if (what.equals("start")) {
			return mc -> {
				java.util.Arrays.fill(chunkWatch, 0);
				for (int i = 0; i < chunkCensus.length(); i++) {
					chunkCensus.set(i, 0);
				}
				chunkCensusRuns.set(0);
				chunkWatchOn = true;
				chunkWatchStart = System.nanoTime();
				long[] last = {0};
				double[] prev = {Double.NaN, 0};
				it.unimi.dsi.fastutil.longs.LongOpenHashSet seen = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
				chunkWatchSeen = seen;
				background.add(m2 -> {
					if (!chunkWatchOn) {
						return true;
					}
					long now = System.nanoTime();
					if (m2.player == null || m2.level == null || now - last[0] < 100_000_000L) {
						return false;
					}
					last[0] = now;
					var cs = m2.level.getChunkSource();
					int rd = m2.options.getEffectiveRenderDistance() - 1;
					int pcx = m2.player.blockPosition().getX() >> 4, pcz = m2.player.blockPosition().getZ() >> 4;
					int m4 = 0, m8 = 0, mr = 0;
					for (int dz = -rd; dz <= rd; dz++) {
						for (int dx = -rd; dx <= rd; dx++) {
							int d2 = dx * dx + dz * dz;
							if (d2 > rd * rd) {
								continue;
							}
							if (cs.getChunk(pcx + dx, pcz + dz, false) != null) {
								seen.add(net.minecraft.world.level.ChunkPos.pack(pcx + dx, pcz + dz));
								continue;
							}
							mr++;
							if (d2 <= 64) {
								m8++;
							}
							if (d2 <= 16) {
								m4++;
							}
						}
					}
					double vx = Double.isNaN(prev[0]) ? 0 : m2.player.getX() - prev[0], vz = Double.isNaN(prev[0]) ? 0 : m2.player.getZ() - prev[1];
					prev[0] = m2.player.getX();
					prev[1] = m2.player.getZ();
					double len = Math.sqrt(vx * vx + vz * vz);
					int ahead = 0;
					if (len > 1e-3) {
						for (int b = 0; b <= rd * 16; b += 8) {
							int cx = (int) Math.floor(m2.player.getX() + vx / len * b) >> 4, cz = (int) Math.floor(m2.player.getZ() + vz / len * b) >> 4;
							if (cs.getChunk(cx, cz, false) == null) {
								break;
							}
							ahead = b;
						}
					} else {
						ahead = rd * 16;
					}
					var server = m2.getSingleplayerServer();
					double tick = server == null ? 0 : server.getCurrentSmoothedTickTime();
					if (server != null && now - chunkCensusLast > 500_000_000L) {
						chunkCensusLast = now;
						var dimKey = m2.level.dimension();
						int ccx = pcx, ccz = pcz, crd = rd;
						server.execute(() -> {
							var sl = server.getLevel(dimKey);
							if (sl == null) {
								return;
							}
							var map = sl.getChunkSource().chunkMap;
							for (int dz = -crd; dz <= crd; dz++) {
								for (int dx = -crd; dx <= crd; dx++) {
									if (dx * dx + dz * dz > crd * crd) {
										continue;
									}
									var h = map.getUpdatingChunkIfPresent(net.minecraft.world.level.ChunkPos.pack(ccx + dx, ccz + dz));
									var st = h == null ? null : h.getPersistedStatus();
									chunkCensus.incrementAndGet(st == null ? 0 : st.getIndex() + 1);
								}
							}
							chunkCensusRuns.incrementAndGet();
						});
					}
					chunkWatch[0]++;
					chunkWatch[1] += m4;
					chunkWatch[2] += m8;
					chunkWatch[3] += mr;
					chunkWatch[4] += ahead;
					chunkWatch[5] += tick;
					chunkWatch[6] = Math.max(chunkWatch[6], tick);
					try {
						// Big Globe's worker pool: busy threads, its size, tasks waiting for it
						var pool = (java.util.concurrent.ThreadPoolExecutor) Class.forName("builderb0y.bigglobe.util.BigGlobeThreadPool").getField("POOL").get(null);
						chunkWatch[7] += pool.getActiveCount();
						chunkWatch[8] = Math.max(chunkWatch[8], pool.getPoolSize());
						chunkWatch[9] += pool.getQueue().size();
					} catch (ReflectiveOperationException | RuntimeException ignored) {
					}
					if (server != null) {
						var sl = server.getLevel(m2.level.dimension());
						if (sl != null) {
							chunkWatch[10] += sl.getChunkSource().getPendingTasksCount();
						}
					}
					if (net.minecraft.util.Util.backgroundExecutor().service() instanceof java.util.concurrent.ForkJoinPool fj) {
						chunkWatch[11] += fj.getActiveThreadCount();
						chunkWatch[12] += fj.getQueuedSubmissionCount() + fj.getQueuedTaskCount();
					}
					return false;
				});
				return true;
			};
		}
		return mc -> {
			chunkWatchOn = false;
			double n = Math.max(1, chunkWatch[0]);
			StringBuilder census = new StringBuilder("chunk census (avg chunks within the view per status):");
			int runs = Math.max(1, chunkCensusRuns.get());
			var statuses = net.minecraft.world.level.chunk.status.ChunkStatus.getStatusList();
			for (int i = 0; i < chunkCensus.length(); i++) {
				long c = chunkCensus.get(i);
				if (c > 0) {
					census.append(' ').append(i == 0 ? "none" : statuses.get(i - 1).getName()).append('=')
						.append(String.format(Locale.ROOT, "%.0f", c / (double) runs));
				}
			}
			log(census.toString());
			try {
				var pool = (java.util.concurrent.ThreadPoolExecutor) Class.forName("builderb0y.bigglobe.util.BigGlobeThreadPool").getField("POOL").get(null);
				log("bg pool core " + pool.getCorePoolSize() + " max " + pool.getMaximumPoolSize() + " size " + pool.getPoolSize() + ", cpus "
					+ Runtime.getRuntime().availableProcessors() + ", completed " + pool.getCompletedTaskCount() + ", " + dev.extremehorizons.core.GenOrder.stats()
					+ ", budget " + dev.extremehorizons.core.CpuBudget.stats());
			} catch (ReflectiveOperationException | RuntimeException e) {
				log("bg pool: " + e);
			}
			try {
				log(dev.extremehorizons.compat.bigglobe.BigGlobeTints.forestStats());
			} catch (LinkageError | RuntimeException e) {
				log("forest stats: " + e);
			}
			result(String.format(Locale.ROOT, "chunkwatch %s samples=%d missing r4=%.1f r8=%.1f rd=%.1f (avg chunks) ahead=%.0f blocks server tick avg=%.1f max=%.1f ms"
				+ " | bg pool active %.1f of %d, queued %.0f | server pending %.0f | worker pool active %.1f queued %.0f | chunks seen in view %.1f/s", name,
				(int) chunkWatch[0], chunkWatch[1] / n, chunkWatch[2] / n, chunkWatch[3] / n, chunkWatch[4] / n, chunkWatch[5] / n, chunkWatch[6],
				chunkWatch[7] / n, (int) chunkWatch[8], chunkWatch[9] / n, chunkWatch[10] / n, chunkWatch[11] / n, chunkWatch[12] / n,
				chunkWatchSeen == null ? 0 : chunkWatchSeen.size() / ((System.nanoTime() - chunkWatchStart) / 1e9)));
			return true;
		};
	}

	private Step flyGroundStep(double dx, double dz, double speed, double sec, double height) {
		double len = Math.sqrt(dx * dx + dz * dz);
		double ux = dx / len, uz = dz / len;
		long[] t0 = {0};
		double[] origin = new double[3];
		double[] y = {Double.NaN};
		boolean[] routed = {false};
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap heights = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
		Step mover = mc -> {
			if (mc.player == null) {
				return true;
			}
			var server = mc.getSingleplayerServer();
			var sl = server == null ? null : server.getLevel(mc.level.dimension());
			if (t0[0] == 0) {
				t0[0] = System.nanoTime();
				if (!routed[0]) {
					origin[0] = mc.player.getX();
					origin[2] = mc.player.getZ();
				}
			}
			double el = (System.nanoTime() - t0[0]) / 1e9;
			double d = speed * Math.min(el, sec);
			double x = origin[0] + ux * d, z = origin[2] + uz * d;
			// the highest ground from here to 3 s ahead, every 16 blocks (the generator's own height, cached)
			int top = Integer.MIN_VALUE;
			for (double a = 0; a <= speed * 3 + 16; a += 16) {
				int gx = (int) Math.floor(x + ux * a) >> 4 << 4, gz = (int) Math.floor(z + uz * a) >> 4 << 4;
				long k = ((long) gx << 32) | (gz & 0xFFFFFFFFL);
				int h;
				if (heights.containsKey(k)) {
					h = heights.get(k);
				} else if (sl != null) {
					var cs = sl.getChunkSource();
					h = cs.getGenerator().getBaseHeight(gx + 8, gz + 8, net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, sl, cs.randomState());
					h = Math.max(h, sl.getSeaLevel());
					heights.put(k, h);
				} else {
					h = (int) mc.player.getY();
				}
				top = Math.max(top, h);
			}
			double want = top + height;
			// up at once, down at most 10 blocks a second
			y[0] = Double.isNaN(y[0]) ? want : want > y[0] ? want : Math.max(want, y[0] - 10.0 / 20);
			mc.player.setDeltaMovement(0, 0, 0);
			mc.player.setPos(x, y[0], z);
			return el >= sec;
		};
		// the route's ground up front (every 4 blocks along it, the cells the mover looks up), then the flight in the background
		// from the next tick: the long frame of the reading stays out of a perf window that starts right after this step
		return mc -> {
			if (mc.player == null) {
				return true;
			}
			if (routed[0]) {
				background.add(mover);
				return true;
			}
			origin[0] = mc.player.getX();
			origin[2] = mc.player.getZ();
			routed[0] = true;
			var server = mc.getSingleplayerServer();
			var sl = server == null ? null : server.getLevel(mc.level.dimension());
			long t = System.nanoTime();
			if (sl != null) {
				var cs = sl.getChunkSource();
				for (double a = 0; a <= speed * sec + speed * 3 + 32; a += 4) {
					int gx = (int) Math.floor(origin[0] + ux * a) >> 4 << 4, gz = (int) Math.floor(origin[2] + uz * a) >> 4 << 4;
					long k = ((long) gx << 32) | (gz & 0xFFFFFFFFL);
					if (!heights.containsKey(k)) {
						int h = cs.getGenerator().getBaseHeight(gx + 8, gz + 8, net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, sl, cs.randomState());
						heights.put(k, Math.max(h, sl.getSeaLevel()));
					}
				}
			}
			log(String.format(Locale.ROOT, "flyground: %d ground cells of the route read in %.0f ms", heights.size(), (System.nanoTime() - t) / 1e6));
			return false;
		};
	}

	private Step flyStep(double dx, double dz, double speed, double sec) {
		double len = Math.sqrt(dx * dx + dz * dz);
		double ux = dx / len, uz = dz / len;
		long[] t0 = {0};
		double[] origin = new double[3];
		return mc -> {
			if (mc.player == null) {
				return true;
			}
			if (t0[0] == 0) {
				t0[0] = System.nanoTime();
				origin[0] = mc.player.getX();
				origin[1] = mc.player.getY();
				origin[2] = mc.player.getZ();
			}
			double el = (System.nanoTime() - t0[0]) / 1e9;
			double d = speed * Math.min(el, sec);
			mc.player.setDeltaMovement(0, 0, 0);
			mc.player.setPos(origin[0] + ux * d, origin[1], origin[2] + uz * d);
			return el >= sec;
		};
	}

	/** a density function from the registry, its noises wired to this world (null when missing) */
	private static net.minecraft.world.level.levelgen.DensityFunction wiredDensity(net.minecraft.server.MinecraftServer server,
		net.minecraft.server.level.ServerLevel sl, String name) {
		var rs = sl.getChunkSource().randomState();
		var reg = server.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.DENSITY_FUNCTION);
		var f = reg.getValue(net.minecraft.resources.Identifier.parse(name));
		if (f == null) {
			return null;
		}
		return f.mapAll(new net.minecraft.world.level.levelgen.DensityFunction.Visitor() {
			@Override
			public net.minecraft.world.level.levelgen.DensityFunction apply(net.minecraft.world.level.levelgen.DensityFunction d) {
				return d;
			}

			@Override
			public net.minecraft.world.level.levelgen.DensityFunction.NoiseHolder visitNoise(net.minecraft.world.level.levelgen.DensityFunction.NoiseHolder h) {
				return new net.minecraft.world.level.levelgen.DensityFunction.NoiseHolder(h.noiseData(), rs.getOrCreateNoise(h.noiseData().unwrapKey().orElseThrow()));
			}
		});
	}

	/**
	 * bgspawns <distBlocks> <sideChunks>: a patch of real Big Globe chunks (nothing ticks in them: the tree markers
	 * stay) against BigGlobeExactTrees' computed spots
	 */
	private Step bgSpawnsStep(int dist, int side) {
		PatchGen[] gen = {null};
		Thread[] worker = {null};
		java.util.Map<Long, java.util.List<String>> markers = new java.util.concurrent.ConcurrentHashMap<>();
		java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean();
		java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();
		return mc -> {
			var server = mc.getSingleplayerServer();
			if (failed.get() || server == null || mc.player == null || mc.level == null) {
				return true;
			}
			var dim = mc.level.dimension();
			if (gen[0] != null && gen[0].done) {
				if (worker[0] == null) {
					log(String.format(java.util.Locale.ROOT, "bgspawns: %d chunks generated in %.1f s", markers.size(), gen[0].seconds));
					worker[0] = new Thread(() -> {
						try {
							result(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.spawnCheck(server.getLevel(dim), markers));
						} catch (Throwable t) {
							log("bgspawns failed: " + t);
							t.printStackTrace();
						}
					}, "eh-bgspawns");
					worker[0].setDaemon(true);
					worker[0].start();
					return false;
				}
				return !worker[0].isAlive();
			}
			if (pending.compareAndSet(false, true)) {
				double px = mc.player.getX(), pz = mc.player.getZ();
				server.execute(() -> {
					try {
						var sl = server.getLevel(dim);
						if (gen[0] == null) {
							gen[0] = new PatchGen(dist, side, px, pz, dev.extremehorizons.world.PregenBand.ticketType(),
								c -> markers.put(c.getPos().pack(), dev.extremehorizons.compat.bigglobe.BigGlobeCompat.markers(c)));
						}
						gen[0].step(sl);
					} catch (Throwable t) {
						log("bgspawns failed: " + t);
						failed.set(true);
					}
					pending.set(false);
				});
			}
			return false;
		};
	}

	/**
	 * bgshapes <distBlocks> <sideChunks>: real Big Globe trees grown (patch generated, the player flown there so their
	 * markers tick) against the trees BigGlobeTreeGrower grows at the computed spots, block by block
	 */
	private Step bgShapesStep(int dist, int side) {
		PatchGen[] gen = {null};
		java.util.List<Long> chunks = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
		long[] phaseStart = {0};
		int[] phase = {0}; // 0 generate, 1 fly there + wait for the markers, 2 capture, 3 compare
		java.util.concurrent.atomic.AtomicInteger markers = new java.util.concurrent.atomic.AtomicInteger(-1);
		java.util.concurrent.atomic.AtomicReference<java.util.Map<Long, String>> real = new java.util.concurrent.atomic.AtomicReference<>();
		java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean();
		java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();
		Thread[] worker = {null};
		double[] start = {Double.NaN, 0};
		return mc -> {
			var server = mc.getSingleplayerServer();
			if (failed.get() || server == null || mc.player == null || mc.level == null) {
				return true;
			}
			var dim = mc.level.dimension();
			if (Double.isNaN(start[0])) {
				start[0] = mc.player.getX();
				start[1] = mc.player.getZ();
			}
			switch (phase[0]) {
				case 0 -> {
					if (gen[0] != null && gen[0].done) {
						int cx = ((int) Math.floor(start[0] + dist) >> 4) + side / 2, cz = (int) Math.floor(start[1]) >> 4;
						log(String.format(java.util.Locale.ROOT, "bgshapes: %d chunks generated in %.1f s, flying to chunk %d %d", chunks.size(), gen[0].seconds, cx, cz));
						serverCommand(mc, String.format(java.util.Locale.ROOT, "tp @s %d 400 %d", cx * 16 + 8, cz * 16 + 8));
						phase[0] = 1;
						phaseStart[0] = System.currentTimeMillis();
						return false;
					}
					if (pending.compareAndSet(false, true)) {
						double px = start[0], pz = start[1];
						server.execute(() -> {
							try {
								if (gen[0] == null) {
									gen[0] = new PatchGen(dist, side, px, pz, dev.extremehorizons.world.PregenBand.ticketType(), c -> chunks.add(c.getPos().pack()));
								}
								gen[0].step(server.getLevel(dim));
							} catch (Throwable t) {
								log("bgshapes failed: " + t);
								failed.set(true);
							}
							pending.set(false);
						});
					}
					return false;
				}
				case 1 -> {
					long waited = System.currentTimeMillis() - phaseStart[0];
					if (waited > 5000 && (markers.get() == 0 || waited > 90_000)) {
						log("bgshapes: " + markers.get() + " markers left after " + waited / 1000 + " s");
						phase[0] = 2;
						return false;
					}
					if (pending.compareAndSet(false, true)) {
						server.execute(() -> {
							markers.set(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.markerCount(server.getLevel(dim), new java.util.ArrayList<>(chunks)));
							pending.set(false);
						});
					}
					return false;
				}
				case 2 -> {
					if (real.get() != null) {
						phase[0] = 3;
						return false;
					}
					if (pending.compareAndSet(false, true)) {
						server.execute(() -> {
							real.set(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.captureTrees(server.getLevel(dim), new java.util.ArrayList<>(chunks)));
							pending.set(false);
						});
					}
					return false;
				}
				default -> {
					if (worker[0] == null) {
						worker[0] = new Thread(() -> {
							try {
								// the real tree blocks, for comparing runs (tools: python)
								try (var w = java.nio.file.Files.newBufferedWriter(java.nio.file.Path.of("bgtrees-real.txt"))) {
									for (var e : real.get().entrySet()) {
										long p = e.getKey();
										w.write(net.minecraft.core.BlockPos.getX(p) + " " + net.minecraft.core.BlockPos.getY(p) + " " + net.minecraft.core.BlockPos.getZ(p) + " " + e.getValue());
										w.newLine();
									}
								}
								result(dev.extremehorizons.compat.bigglobe.BigGlobeCompat.shapeCheck(server.getLevel(dim), new java.util.ArrayList<>(chunks), real.get()));
							} catch (Throwable t) {
								log("bgshapes compare failed: " + t);
								t.printStackTrace();
							}
						}, "eh-bgshapes");
						worker[0].setDaemon(true);
						worker[0].start();
						return false;
					}
					return !worker[0].isAlive();
				}
			}
		};
	}

	/** farcheck <distBlocks> <sideChunks> [levels, comma separated]: see FarCheck */
	private Step farCheckStep(int dist, int side, String levelList, boolean threeD, boolean settle) {
		return farCheckStep(dist, side, levelList, threeD, settle, 150, false);
	}

	private Step farCheckStep(int dist, int side, String levelList, boolean threeD, boolean settle, int settleSeconds, boolean settleOnly) {
		FarCheck[] fc = {null};
		Thread[] worker = {null};
		java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean();
		java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();
		int[] levels = java.util.Arrays.stream(levelList.split(",")).mapToInt(Integer::parseInt).toArray();
		return mc -> {
			var server = mc.getSingleplayerServer();
			if (failed.get() || server == null || mc.player == null || mc.level == null) {
				return true;
			}
			var dim = mc.level.dimension();
			if (fc[0] != null && fc[0].generated) {
				if (worker[0] == null) {
					worker[0] = new Thread(() -> {
						try {
							result(fc[0].compare(server.getLevel(dim)));
						} catch (Throwable t) {
							log("farcheck compare failed: " + t);
						}
					}, "eh-farcheck-compare");
					worker[0].setDaemon(true);
					worker[0].start();
					return false;
				}
				return !worker[0].isAlive();
			}
			if (pending.compareAndSet(false, true)) {
				double px = mc.player.getX(), pz = mc.player.getZ();
				server.execute(() -> {
					try {
						var sl = server.getLevel(dim);
						if (fc[0] == null) {
							fc[0] = new FarCheck(dist, side, levels, px, pz, dev.extremehorizons.world.PregenBand.ticketType(),
								java.nio.file.Path.of("farcheck-store-" + System.currentTimeMillis()));
							fc[0].threeD = threeD;
							fc[0].settle = settle;
							fc[0].settleLimitNanos = settleSeconds * 1_000_000_000L;
							fc[0].settleOnly = settleOnly;
						}
						fc[0].stepServer(sl);
					} catch (Throwable t) {
						log("farcheck failed: " + t);
						failed.set(true);
					}
					pending.set(false);
				});
			}
			return false;
		};
	}

	/** srvgen <status> <side> <cap> [offsetChunks]: see SrvGen */
	private Step srvGenStep(String status, int side, int cap, int offset, boolean hash) {
		SrvGen[] gen = {null};
		java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean();
		java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
		return mc -> {
			var server = mc.getSingleplayerServer();
			if (finished.get() || server == null || mc.player == null || mc.level == null) {
				return true;
			}
			if (pending.compareAndSet(false, true)) {
				double px = mc.player.getX(), pz = mc.player.getZ();
				var dim = mc.level.dimension();
				server.execute(() -> {
					try {
						var sl = server.getLevel(dim);
						if (gen[0] == null) {
							gen[0] = new SrvGen(status, side, cap, offset, sl, px, pz, dev.extremehorizons.world.PregenBand.ticketType());
							gen[0].hash = hash;
						}
						if (gen[0].step(server, sl)) {
							result(gen[0].result);
							finished.set(true);
						}
					} catch (Throwable t) {
						log("srvgen failed: " + t);
						finished.set(true);
					}
					pending.set(false);
				});
			}
			return false;
		};
	}

	private Step genBenchStep(int threads) {
		Thread[] worker = {null};
		return mc -> {
			if (worker[0] == null) {
				worker[0] = new Thread(() -> {
					try {
						result(GenBench.run(mc, threads));
					} catch (Throwable t) {
						log("genbench failed: " + t);
					}
				}, "eh-genbench");
				worker[0].setDaemon(true);
				worker[0].start();
				return false;
			}
			return !worker[0].isAlive();
		};
	}

	/**
	 * Accuracy of seed generation's terrain surface against the real chunks the server made (loaded chunks within
	 * radius chunks): the real surface is the highest full opaque block that is not part of a tree. Blending off
	 * (direct density) and on (vanilla's cell interpolation).
	 */
	private Step surfCheckStep(int radius) {
		boolean[] done = {false};
		return mc -> {
			if (done[0]) {
				return true;
			}
			done[0] = true;
			var server = mc.getSingleplayerServer();
			var sl = server.getLevel(mc.level.dimension());
			int pcx = mc.player.blockPosition().getX() >> 4, pcz = mc.player.blockPosition().getZ() >> 4;
			java.util.List<int[]> cols = new java.util.ArrayList<>(); // x, z, real top
			server.submit(() -> {
				var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
				for (int cz = pcz - radius; cz <= pcz + radius; cz++) {
					for (int cx = pcx - radius; cx <= pcx + radius; cx++) {
						var c = sl.getChunkSource().getChunkNow(cx, cz);
						if (c == null) {
							continue;
						}
						for (int z = 0; z < 16; z++) {
							for (int x = 0; x < 16; x++) {
								int y = c.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z);
								for (; y > sl.getMinY(); y--) {
									var st = c.getBlockState(pos.set(x, y, z));
									if (st.isSolidRender() && !st.is(net.minecraft.tags.BlockTags.LOGS) && !st.is(net.minecraft.tags.BlockTags.LEAVES)) {
										break;
									}
								}
								cols.add(new int[] {cx * 16 + x, cz * 16 + z, y});
							}
						}
					}
				}
			}).join();
			StringBuilder out = new StringBuilder("surfcheck columns=" + cols.size());
			// blending off / on; flat caches read per block (as before) / per quart column (the game's way)
			for (int pass = 0; pass < 4; pass++) {
				boolean blend = pass >= 1, quart = pass == 2 || pass == 0;
				if (pass == 3) {
					quart = true; // again, for the time (the first pass with a mode pays the JIT)
				}
				dev.extremehorizons.gen.SeedContext.blendEnabled = blend;
				dev.extremehorizons.gen.SeedContext.quartFlat(quart);
				var ctx = dev.extremehorizons.gen.SeedContext.create(sl);
				if (ctx == null) {
					result("surfcheck: no seed context");
					return true;
				}
				var s = ctx.sampler();
				s.setSampleSpacing(1);
				long exact = 0, within1 = 0, absSum = 0, over4 = 0;
				long t0 = System.nanoTime();
				for (int[] col : cols) {
					int h = s.surface(col[0], col[1], 1);
					int d = Math.abs(h - col[2]);
					exact += d == 0 ? 1 : 0;
					within1 += d <= 1 ? 1 : 0;
					over4 += d > 4 ? 1 : 0;
					absSum += d;
				}
				out.append(String.format(java.util.Locale.ROOT, "%n  blend %s, flat caches per %s: exact %.2f%%, within 1 %.2f%%, over 4 off %.2f%%, mean |diff| %.3f, %.0f ms", blend ? "on" : "off",
					quart ? "quart" : "block", 100.0 * exact / cols.size(), 100.0 * within1 / cols.size(), 100.0 * over4 / cols.size(), absSum / (double) cols.size(),
					(System.nanoTime() - t0) / 1e6));
			}
			dev.extremehorizons.gen.SeedContext.blendEnabled = true;
			dev.extremehorizons.gen.SeedContext.quartFlat(true);
			result(out.toString());
			return true;
		};
	}

	/**
	 * tpsite <name text> <min distance> <height> <timeout s>: waits for the structure scan, then teleports to look at
	 * the nearest scouted site whose set name contains the text and that is at least min distance blocks away
	 * (from 120 blocks south of it, looking north and down)
	 */
	private Step tpSiteStep(String text, int minDist, int height, int timeoutSec) {
		long[] t0 = {0};
		return mc -> {
			if (t0[0] == 0) {
				t0[0] = System.nanoTime();
			}
			LodManager m = LodManager.get();
			var sites = m == null ? null : m.structureSites();
			if (sites == null) {
				if ((System.nanoTime() - t0[0]) / 1e9 > timeoutSec) {
					log("tpsite: no structure scan");
					return true;
				}
				return false;
			}
			double px = mc.player.getX(), pz = mc.player.getZ();
			for (var s : sites) {
				double x = s.cx() * 16 + 8, z = s.cz() * 16 + 8;
				if (s.name().contains(text) && Math.hypot(x - px, z - pz) >= minDist) {
					serverCommand(mc, String.format(java.util.Locale.ROOT, "tp @s %.0f %d %.0f 180 35", x, height, z + 120));
					result(String.format(java.util.Locale.ROOT, "tpsite %s at %.0f,%.0f (%d sites scanned) | %s", s.name(), x, z, sites.size(), m.exactProgress()));
					return true;
				}
			}
			log("tpsite: no site matching " + text + " among " + sites.size());
			return true;
		};
	}

	private Step quitStep() {
		return mc -> {
			if (!finished) {
				finished = true;
				log("quit");
				try {
					Files.writeString(out.resolve("DONE"), "done\n", StandardCharsets.UTF_8);
					Files.deleteIfExists(dir.resolve("script.running"));
				} catch (IOException ignored) {
				}
				mc.stop();
			}
			return true;
		};
	}
}
