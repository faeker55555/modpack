# Smoothness: where the frame spikes came from and what holds them down (s-0535)

Average fps was never the problem. Single frames of 50 to 330 ms were, and none of them was GPU time.

| cause | where | fix | measured |
|---|---|---|---|
| one `vkAllocateMemory` / `vkFreeMemory` per section, on the render thread; a chunk border freed a whole row in one frame | `RtRenderer.putSection`, `retire` | `vk/VramPool`: 64 MB blocks with a free list, grown and released by a background thread | worst upload frame 16.7 -> 0.9 ms (forest), 16.1 -> 0.8 ms (cave), all sections loaded in 41 instead of 181 ms, images bit-identical |
| up to 16 sections meshed on the render thread in one frame, 2 to 10 ms each | `RtController.processDirty` | `mc/AsyncMesher`: the render thread copies the 3x3x3 sections around the target (about 20 us), three workers mesh. Your own edits within 40 blocks still appear in the same frame, up to 3 ms per frame | live forest flight p99 73.3 -> 12.5 ms |
| every new texel gets up to 10 paths in the frame it appears | `pass_trace` | the wish of every texel is summed in `pass_compact` before tracing (`winWant`) and scaled to `adaptive.budgetMs`. What a calm scene needs all the time is never cut | teleport into a cave, worst frame 38.7 -> 23.5 ms |
| a full texel cache left new texels without a slot: they were skipped and stayed black | `pass_primary` `claimTexel` | evict the entry unseen for the longest time, by age class so the 4x4 tiles stay together; `pass_resolve` borrows light from a pixel close by if there is still no slot | view first seen after 720 frames of flight: 1,140,300 -> 20 wrongly black pixels, 8.3 -> 43.9 dB after 60 frames |
| 24 neighbour searches of up to 8 reads each once the table is full | `recon_body.glsl` | search each 4x4 tile once, then read next to it | flight 9 to 19 % less GPU time, same dB |

The black-surface fix has a price: the skipped texels are really traced now, so a long flight costs 7.6 -> about 11 ms GPU time at native 1080p.

## Measure it yourself
- Headless, on real captures (`captures/r_*.rtcap`), all in `harness/`:
  `StreamBench W H a.rtcap` (upload spikes, `-Dstream.modes=dedicated,pool`), `BurstBench W H a.rtcap 0,8` (turns and teleports, budget in ms),
  `BurstBench` with `-Dburst.fly=true -Dburst.bits=21,23 -Dburst.limits=0,8` (long flight, black pixels).
- Live: `MC_W=1920 MC_H=1080 MC_RD=14 ./mcrun.sh test rt autotest/stream_tour.txt`. The perf line ends with `game p50 p95 p99`, the mesh workers and the video memory in use.
- Old paths for comparison: `-Dtexelrt.vramPool=false`, `-Dtexelrt.asyncMesh=false`.

## Rules that keep it smooth
- No Vulkan allocation per section or per frame on the render thread. Take memory from `VramPool`.
- `AsyncMesher` queues its `Done` before it sends triangles to the helper. Whoever handles a helper reply must call `drainWorkers()` first.
- Measure p99 and the worst frame. An average hides everything on this page.
