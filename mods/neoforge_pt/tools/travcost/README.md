# travcost: traversal cost per ray type

The driver's BVH is opaque (Vulkan ray query has no box / triangle counters). This traces the same geometry through its own
two-level binned-SAH BVH. Read it for relative hot spots, not as NVIDIA's numbers. Rays are per pixel at half resolution
(the renderer traces per texel); mirror, water, glass and fog rays and second bounces are not traced. The lamp rays imitate
the samplers (one CDF sample / 24-candidate RIS), they do not run the shader, and shadow roulette is not modelled.

    # 1. dump chosen frames (pick the slowest from sequence_bench.csv)
    HARNESS_MAIN=SequenceBench JAVA_OPTS="-Xmx8g -Dtexelrt.keepGeometry=true -Dseqbench.dumpFrames=415" bash harness.sh OUT capture.rtseq 0
    # 2. trace and plot
    g++ -O3 -march=native -std=c++17 -pthread tools/travcost/travcost.cpp -o travcost
    ./travcost OUT/scene_415.bin OUT/f415
    python3 tools/travcost/plot.py OUT f415        # OUT/f415.png, OUT/TABLE.md
