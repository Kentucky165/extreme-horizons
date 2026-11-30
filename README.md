<p align="center">
  <img src="branding/banner.png" alt="Extreme Horizons: far terrain to the horizon, seen from above the clouds">
</p>

<h1 align="center">Extreme Horizons</h1>

<p align="center">
  <img alt="Minecraft 26.1 and 26.1.2" src="https://img.shields.io/badge/Minecraft-26.1%20%7C%2026.1.2-5b8731?style=flat-square">
  <img alt="Fabric" src="https://img.shields.io/badge/loader-Fabric-c6bba5?style=flat-square">
  <img alt="Java 25" src="https://img.shields.io/badge/Java-25-e76f00?style=flat-square">
  <img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-3d8bd9?style=flat-square">
  <img alt="Made with AI" src="https://img.shields.io/badge/made%20with-AI-6b7cff?style=flat-square">
</p>

> [!TIP]
> This mod is a small project I want to maintain with Claude. The reason behind me releasing this is not because I want to make money (I don't think modding is profitable anyways). I'm releasing this mod so everybody, including me, has lots of different alternatives of LOD mods to try to match their taste and have a bigger overall choice. I'm not planning to compete with human made mods because mine is genuinely nothing compared to human written code. I am also writing this because I want to address the AI controversy. Even though I use AI assistants on a daily basis to help me make my own small projects, I do not believe projects like mine should make money instead of projects that have real people using tons (way more than I did) of their valuable time and knowledge just for a minecraft mod. This is why the project is free and open-source as I want to show people projects that I find pretty cool and have a small community of people giving feedback and helping this project have fewer issues and more improvements. However if you don't want to be associated with this mod, leave this page as it is your choice and it's completely understandable.

Extreme Horizons is a level-of-detail (LOD) mod for Minecraft 26.1 and 26.1.2 on Fabric. It draws the terrain past your render
distance as voxels with real block textures, out to the whole world. The default view is 4,096 chunks (65,536 blocks)
in every direction, and the slider goes up to 4,194,304 chunks, which reaches the world border.

It was built for frame rate first. Without a shader pack, the full default view costs about 1 ms of GPU time and
0.1 ms of render-thread CPU per frame on an RTX 4060.

> [!IMPORTANT]
> **This mod is in early beta.** Expect some visual artifacts, especially in Big Globe worlds, where the far
> terrain can have gaps or shift a little as the real chunks load in. More fixes will follow as people play it
> and report what they find, and every report helps. If something looks wrong, please
> [open an issue](../../issues) with a screenshot and your mod list.

<p align="center">
  <img src="branding/screenshots/above-the-clouds.jpg" width="49%" alt="Mountains and cherry groves under a sea of clouds">
  <img src="branding/screenshots/sunset-peaks.jpg" width="49%" alt="Snowy peaks at sunset with low clouds">
  <img src="branding/screenshots/cherry-coast.jpg" width="49%" alt="A cherry grove and savanna running to a far coast">
  <img src="branding/screenshots/aurora.jpg" width="49%" alt="Jagged peaks at night under an aurora">
</p>
<p align="center"><sub>In-game screenshots with the Solas shader pack. Everything past about 200 blocks is Extreme Horizons.</sub></p>

## Install

1. Install Fabric Loader 0.18.4 or newer for Minecraft 26.1 or 26.1.2, and Fabric API.
2. Download the newest `extremehorizons-<version>.jar` from [Releases](../../releases) and put it in your `mods` folder.
3. Start the game. F7 opens the settings, F6 turns the LODs on and off.

You need Java 25 (Minecraft 26.1 needs it anyway) and a GPU with OpenGL 4.5, which means a GTX 900, RX 400 or anything
newer. On an older GPU the mod writes a line to the log and stays off.

## Recommended mods

| Mod | Why |
|---|---|
| [Sodium](https://modrinth.com/mod/sodium) 0.8.9 (26.1) or 0.9.x (26.1.2) | Faster rendering of the real chunks. The LODs are hidden exactly where Sodium drew a chunk. |
| [Iris](https://modrinth.com/mod/iris) 1.10.x (26.1) or 1.11.x (26.1.2) | Shader packs (see below). |
| [Mod Menu](https://modrinth.com/mod/modmenu) | A settings button in the mod list. |
| [ImmediatelyFast](https://modrinth.com/mod/immediatelyfast) and [BadOptimizations](https://modrinth.com/mod/badoptimizations) | Together they gave 2 to 6% more fps with Extreme Horizons running (RTX 4060, 1440p). |
| Any zoom mod, like [Zoomify](https://modrinth.com/mod/zoomify) or [Ok Zoomer](https://modrinth.com/mod/ok-zoomer) | Zooming in sharpens the LODs where you look. The spyglass does it too. |

Some mods don't work with it:

- With [C2ME](https://modrinth.com/mod/c2me-fabric) (0.3.7 alpha) or [Moonrise](https://modrinth.com/mod/moonrise-opt) (1.0.3) installed, building LODs fails.
- [Terralith](https://modrinth.com/datapack/terralith) isn't supported yet. With it installed, the game opens on a screen
  that says so and no world can be played. Support is close.
- [Structure Layout Optimizer](https://modrinth.com/mod/structure-layout-optimizer) changes how structures are laid
  out, so the LODs show different villages and ruins than the ones you find when you get there.
- [Lithium](https://modrinth.com/mod/lithium) works, but it cost 4 to 8% fps in our tests. It does make server-side
  chunk generation about 5% faster.

## Big Globe

[Big Globe](https://modrinth.com/mod/big-globe) is supported in **version 6.2.1 only** (for Minecraft 26.1). Extreme
Horizons calls into Big Globe's internals, so other versions are not supported and can crash.

In a Big Globe world the far terrain comes from Big Globe's own column scripts, the same terrain its Distant Horizons
support makes. Grass, leaves and water get Big Globe's colours, its trees follow its own tree rules, and its built-in LOD
renderer is switched off. Big Globe columns are expensive (about 150 ms per node and thread), so the first full view
takes a few minutes. After that, saved LODs load in a few seconds.

## Shader packs

Shader packs that support Distant Horizons work. The pack's own LOD programs light and fog the LODs, and the LOD faces
use the real block textures. Tested in game with Complementary Reimagined, Bliss and Solas. Bliss and Solas get a few
small fixes as Iris loads them, for seams where the real chunks end. Your pack files aren't changed.

## Multiplayer

On a server, LODs are built from the chunks the server sends you, and they're saved per server. Seed generation and
exact generation need singleplayer, because they use the integrated server's world generator. Server play has had
little testing so far.

## Performance

Culling runs in a single compute pass on the GPU. Faces are greedy-merged, so a flat 32×32 field is one quad, and a quad
is 8 bytes. With no shader pack the full 4,096-chunk view draws 1.0 to 1.5 million quads in 0.65 to 1.0 ms of GPU time
(510 to 600 fps at 1440p). After you join a world, that view is built and on the GPU in 6 to 15 seconds. LODs are
saved with the world, so rejoining shows the full view in about 1.5 seconds.

With a shader pack (Complementary Reimagined r5.9.3, RTX 4060, render distance 12, LODs to 4,096 chunks):

| | No LODs | LODs, overlay | LODs, integrated (default) |
|---|---|---|---|
| 1080p, view from y=110 | 187 fps | 153 fps (1% low 135) | 125 fps (1% low 108) |
| 1080p, ground level | 167 fps | 144 fps (1% low 128) | 129 fps (1% low 116) |
| 1440p, view from y=110 | 118 fps | 99 fps | 84 fps |
| 1440p, ground level | 106 fps | 93 fps | 86 fps |

The integrated mode lets the pack light the LODs, and it looks the best. The overlay mode (`shaderIntegration=false`)
draws the LODs over the pack's sky and is cheaper: at 1080p it holds 120 fps or more, 1% lows included.

The mod also fixes several causes of stutter in the game itself, mostly on NVIDIA: GL calls that queued up on the
driver's thread, per-frame fence waits, a client light engine that copied its whole light map every frame and Big
Globe's worldgen threads crowding out the render thread. Late
frames (shown more than 17.5 ms after the previous one) per 30 seconds of flight at 20 blocks/s over fresh terrain,
with Bliss at 1440p and a 60 fps cap on an RTX 4060 and i7-13700F:

| | LODs on | LODs off |
|---|---|---|
| Normal world | 0 to 1 | 2 to 3 |
| Big Globe world | 0 to 2 | 0 to 2 |

Chunk loading is about as fast as with the LODs off: after a teleport the view filled in 15.3 s, compared with 14.2 s
with LODs off. In Big Globe it took 26 s both ways.

## Controls

| Input | Does |
|---|---|
| F6 | Turns the LODs on or off |
| F7 | Opens the settings (Mod Menu's config button does the same) |
| `/eh` | Shows the status: nodes, quads drawn, GPU and CPU time, stored chunks |
| `/eh set <key> <value>`, `/eh get [key]` | Changes or shows a setting |
| `/eh reload` | Rebuilds every LOD in the current dimension |

## Settings

Most people only need the settings screen (F7). Everything is saved in `config/extremehorizons.properties`.

<details>
<summary>All settings</summary>

| Setting | Default | What it does |
|---|---|---|
| `lodDistanceChunks` | 4096 | How far the LODs reach, in chunks. Up to 4,194,304, the whole world. |
| `quality` | 32 | Nodes per side of each LOD ring. 32 keeps a voxel at about 2 to 4 pixels at 1440p. 24 or 16 is cheaper. |
| `threads` | 3/4 of cores minus 2 | Worker threads that generate and mesh LODs, at low priority. |
| `seedGeneration` | true | Singleplayer: far terrain is built straight from the world seed. |
| `exactGeneration` | true | Singleplayer: near you, LOD data comes from the world's own generator, so terrain, surface blocks, trees and structures from world gen mods show up as they will load. Nothing is written to your save. |
| `exactRadiusChunks` | 0 (auto) | How far exact generation reaches. 0 is render distance + 32. |
| `exactThreads` | 1/3 of cores | Threads for exact generation, at low priority. |
| `structureRadiusChunks` | 192 | Surface structures in this radius (villages, temples, outposts, also from datapacks and mods) are placed into the LODs, so you can spot them from far away or through a spyglass. 0 turns it off. |
| `pregen` | true | Singleplayer: the server generates and saves the real chunks in a band past your view distance, nearest to where you're heading first. The LODs there match what loads later, tree for tree. Your save grows like it would with a pregen mod. It pauses when the server falls behind or you fly faster than about 40 blocks/s. |
| `pregenRadiusChunks` | 32 | Outer edge of that band, in chunks. |
| `pregenStill`, `pregenMoving` | 8, 4 | Chunks the server works on at once for the band, standing still and moving. |
| `framePacing` | 1 | How many frames the CPU may run ahead of the GPU (0 leaves it to the driver). 1 evens out frame times with heavy shader packs. |
| `preciseFrameLimiter` | true | With an fps cap and vsync off, frames are shown on an exact time grid. Vanilla's limiter wakes up late, so its frame timing jitters. |
| `zoomDetail` | true | Zooming (a zoom mod, the spyglass, a low FOV) sharpens the LODs in view and runs exact generation where you aim. |
| `handoverFadeMs` | 750 | When a real chunk loads over its LOD, the LOD fades out over this many milliseconds. 0 turns the fade off. |
| `ingestChunks` | true | Chunks you load are stored as LOD data. They replace the seed terrain there and stay after a restart. |
| `saveLods` | true | Finished LOD meshes are saved and shown from disk the next time you join, so the full view is back in 1.5 to 3 s. Singleplayer saves go in the world folder (`<world>/extremehorizons/<dimension>/lod`, about 20 to 25 MB per view), multiplayer saves in the game folder, per server. A mod update or a change to the terrain settings starts them over. |
| `trees` | true | Approximate forests on seed terrain. |
| `textures` | true | Block textures on LOD faces. |
| `fog` | true | One fog for real chunks and LODs, moved out to the LOD edge. |
| `bigGlobeThreads` | -1 | Caps Big Globe's worldgen threads. -1 is a third of your CPU threads, 0 keeps Big Globe's own setting. Its default (all cores but 4) starved the game: flying at 20 blocks/s with a 60 fps cap gave about 150 late frames per 30 s, and with 8 threads it was 9 to 12, with chunks loading about as fast. |
| `bigGlobeTints` | true | Big Globe worlds: grass, leaf and water colours come from Big Globe's colour scripts. |
| `tintStep` | 16 | Blocks per colour cell for those tints. Far levels use 32 to 64. |
| `canopyDither` | false | Big Globe's far forests as single dithered voxels, with 10% more faces than a solid canopy. |
| `pregenBigGlobe` | false | The pregen band in Big Globe worlds too. Heavy, because their chunks are 2048 blocks tall. |
| `caveDarkness` | false | Underground, fog comes back to the real chunks and turns black, hiding the LOD caves past them. Off by default, since the LODs draw caves themselves. |
| `occlusionCulling` | true | Skips LOD sections hidden behind nearer terrain. |
| `shaderIntegration` | true | With a pack that supports Distant Horizons, the pack lights and fogs the LODs. false draws the LODs over the pack's output, which is faster (see Performance). |
| `shaderDepthPrepass` | true | Integrated mode: a depth pre-pass, so the pack lights each visible LOD pixel once. |
| `shaderSinglePass`, `shaderWaterPrepass` | true | Integrated mode: LOD sections no real chunk overlaps are drawn in one pass, and LOD water gets a depth pre-pass so the pack shades only the water you can see. |
| `disableChunkFade` | true | Turns off the game's fog-coloured chunk fade-in over the LODs. |
| `uploadKiBPerFrame` | 1024 | GPU upload budget per frame. 4096 made Big Globe worlds stutter. Upload speed never limits how fast LODs appear. |
| `debugLevels` | false | Tints each LOD level a different colour. |
| `nvidiaSyncSubmission` | true | NVIDIA: GL calls run on the render thread, not on the driver's own thread. Sodium tries to do the same on NVIDIA, but its hook doesn't run on 26.1. The driver's thread falling behind was the main cause of random 10 to 40 ms frames. |
| `vanillaFenceFix`, `sodiumFenceFix` | true | The game's and Sodium's per-frame fence checks are answered by the frame pacer. Asking the driver can mean waiting out NVIDIA's whole backlog. |
| `threadPriorities` | true | Puts Minecraft's and Big Globe's worldgen threads just below normal priority. They inherited up to "highest" from the render thread. Chunk generation measured just as fast. |
| `batchedUploads` | true | One compute dispatch per frame copies all new LOD geometry into place. It used to be one copy per section. |
| `lightSnapshots` | true | The client light engine publishes copy-on-write snapshots. Vanilla copied the whole light map (3 MB per light layer in Big Globe) every frame the light changed. |
| `lightOffThread`, `lightWorkerBudgetMs` | true, 8 | The client light engine's per-frame update runs on its own thread while the frame renders. Big Globe places its trees after the chunks are sent, over a million block changes in two minutes of flight, and that used to cost the render thread 5 to 20 ms a frame. |
| `packetBudgetMs`, `lightTaskBudgetMs`, `lightCheckBudgetMs`, `frameWorkBudgetMs` | 3, 2, 1.5, 5 | Per-frame time budgets for queued packets, chunk light tasks and client light updates, plus one budget shared by all of them. Vanilla does all of it in one frame. Here the rest waits for the next frame, in order. |

</details>

## How it works

Each LOD level halves the resolution: a voxel is 2^L blocks wide and a section is 32×32×32 voxels. Coarse voxels take
the most common block, with care for the surface so terrain doesn't float or sink. Every face shows the real block
texture once per block, the same as a real chunk, with or without a shader pack.

The terrain data comes from four places, nearest first:

1. Real chunks: the ones you load, plus the pregen band around you. Exact, and they keep caves.
2. Exact generation: the world's own chunk generator runs on private copies of chunks in 8×8-chunk tiles. Measured
   against the chunks the server made later, ground height differs in 0.5 to 0.9% of columns and the top block in 0.2
   to 0.3%. Trees differ more (4 to 16% of tree columns), but vanilla isn't repeatable there either: the same seed
   generated twice differs in 12% of tree columns.
3. Seed generation: a fast approximation from the world's noise, for everything farther out. For modded biomes it learns
   the surface blocks and trees from exact generation, so a modded biome gets its own blocks.
4. Structures: villages, temples and the rest are placed onto the predicted ground from the world's own structure
   pieces.

Rendering is one compute pass that culls every section against the view, the camera-facing sides, last frame's
occlusion and the real chunks that were drawn. It writes indirect draws, near levels first. LODs render into a
reversed-Z depth buffer and are then merged with the game's depth, so real terrain, entities, clouds and water sort
against them correctly.

Caves are drawn only when the camera has no open sky above it. Above ground, the cave region is drawn as the solid
stone it looks like from outside, so caves cost nothing until you're in one.

With a shader pack, Iris is told an LOD renderer is present, and the pack runs its own Distant Horizons programs on the
LOD geometry. Distant Horizons only gives packs one colour per block, so packs paint a fake texture on top
(Complementary uses 3D noise). Here the LOD faces have the real block textures, and that fake texture is removed.

## Limits

- While you move, background LOD work slows down so the game's own chunk loading keeps the frame rate. Far detail
  catches up when you stop.
- Trees near the edge of the real chunks can differ from the real ones by a block or two, since vanilla itself doesn't
  generate them the same way twice. The fade when a chunk loads hides the switch.
- Exact generation costs CPU (about 2.5 s per 8×8-chunk tile per thread in a vanilla world, more with heavy world gen
  mods). If you fly faster than it keeps up, the edge falls back to seed terrain until it catches up.
- Seed-generated terrain only knows the natural world. Player builds show up once their chunks have been loaded.
- Zoom detail is capped at 6,000 extra nodes, so at strong zoom the edges of the view stay a bit coarser than the
  centre.
- Nether: the LODs show the top open floor under the bedrock roof. End: far islands have steep sides, not the tapered
  undersides of the real ones.

## Building from source

```
cd mod
./gradlew build
```

You need JDK 25. If Gradle doesn't find it, set `org.gradle.java.installations.paths` in your
`~/.gradle/gradle.properties`. The jar ends up in `mod/build/libs`. The optional integrations (Sodium, Iris, Mod Menu,
Big Globe) are compile-only dependencies from Modrinth's maven and are never bundled.

`tools/` has the scripts used for testing during development: an in-game test harness driven by script files, plus
image and log comparison tools. They expect a Prism Launcher test instance and aren't needed to build the mod.

## License

MIT. See [LICENSE](LICENSE).
