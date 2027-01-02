#!/usr/bin/env python3
"""Writes faek_frost's data pack: the Snowbound world preset and the ways to get what its seven biomes lack.
usage: gen_data.py REPORT   (REPORT = reports/biome_parameters/minecraft/overworld.json from the vanilla `--reports` run)"""
import json, sys, collections
from pathlib import Path

RES = Path(__file__).resolve().parent.parent / "src/main/resources"
DATA = RES / "data"

def write(path, obj):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(obj, indent=1) + "\n")

# ------------------------------------------------------------------ world preset
CAVES = {"dripstone_caves"}
KEPT = {"lush_caves", "deep_dark"}                 # asked for in u-0551: vanilla places them underground
PEAKS = {"frozen_peaks", "jagged_peaks", "stony_peaks"}
SLOPES = {"snowy_slopes", "grove", "meadow", "cherry_grove", "windswept_hills", "windswept_gravelly_hills", "windswept_forest"}
TREES = ("forest", "taiga", "jungle")

def winter(biome):
    n = biome.split(":")[1]
    if n in CAVES: return None                       # dropped: the nearest surface biome continues underground
    if n in KEPT: return biome
    if "ocean" in n: n = "frozen_ocean"
    elif "river" in n: n = "frozen_river"
    elif "beach" in n or n == "stony_shore": n = "snowy_beach"
    elif n in PEAKS: n = "frozen_peaks"
    elif n in SLOPES: n = "snowy_slopes"
    elif any(t in n for t in TREES): n = "snowy_taiga"
    else: n = "snowy_plains"
    return "minecraft:" + n

entries = []
for e in json.load(open(sys.argv[1]))["biomes"]:
    b = winter(e["biome"])
    if b: entries.append({"biome": b, "parameters": e["parameters"]})
used = collections.Counter(e["biome"] for e in entries)
assert len(used) == 9, used

def noise(settings, source):
    return {"type": "minecraft:noise", "settings": "minecraft:" + settings, "biome_source": source}

write(DATA / "faek_frost/worldgen/world_preset/snowbound.json", {"dimensions": {
    "minecraft:overworld": {"type": "minecraft:overworld",
        "generator": noise("overworld", {"type": "minecraft:multi_noise", "biomes": entries})},
    "minecraft:the_nether": {"type": "minecraft:the_nether",
        "generator": noise("nether", {"type": "minecraft:multi_noise", "preset": "minecraft:nether"})},
    "minecraft:the_end": {"type": "minecraft:the_end", "generator": noise("end", {"type": "minecraft:the_end"})}}})
write(DATA / "minecraft/tags/worldgen/world_preset/normal.json", {"values": ["faek_frost:snowbound"]})
write(DATA / "faek_frost/tags/worldgen/biome/snowbound.json", {"values": sorted(used)})
write(RES / "assets/faek_frost/lang/en_us.json", {"generator.faek_frost.snowbound": "Snowbound (FaekPack)"})
write(RES / "assets/faek_frost/lang/ru_ru.json", {"generator.faek_frost.snowbound": "Снежный мир (FaekPack)"})

# ------------------------------------------------------------------ glacier finds: things preserved in ice
def item(name, weight=1, lo=1, hi=1):
    e = {"type": "minecraft:item", "name": "minecraft:" + name, "weight": weight}
    if hi > 1: e["functions"] = [{"function": "minecraft:set_count", "count": {"type": "minecraft:uniform", "min": lo, "max": hi}}]
    return e

def table(entries):
    return {"type": "minecraft:block", "pools": [{"rolls": 1, "entries": entries}]}

# ordinary ice: everyday plants
PLANTS = [item("cactus", 10), item("sugar_cane", 8), item("fern", 4), item("dandelion", 5), item("poppy", 5),
          item("cornflower", 4), item("wheat_seeds", 3, 1, 3), item("beetroot_seeds", 3), item("carrot", 2), item("potato", 2),
          item("kelp", 5, 1, 2), item("brown_mushroom", 3), item("red_mushroom", 3)]
# packed ice: other climates
EXOTIC = [item("cocoa_beans", 8, 1, 2), item("bamboo", 7, 1, 2), item("melon_seeds", 5), item("pumpkin_seeds", 3), item("cactus", 5),
          item("jungle_sapling", 4), item("acacia_sapling", 4), item("dark_oak_sapling", 3, 2, 4), item("oak_sapling", 5),
          item("birch_sapling", 5), item("cherry_sapling", 2), item("mangrove_propagule", 3), item("azalea", 2),
          item("vine", 4), item("moss_block", 4), item("sea_pickle", 3), item("lily_pad", 2)]
# blue ice: what only lived in places this world does not have
ANCIENT = [item("glow_berries", 8, 1, 3), item("spore_blossom", 2), item("small_dripleaf", 3), item("big_dripleaf", 3),
           item("pointed_dripstone", 6, 1, 3), item("turtle_egg", 2), item("armadillo_scute", 4, 1, 2), item("turtle_scute", 3),
           item("sponge", 3), item("echo_shard", 2), item("flowering_azalea", 3), item("pink_petals", 3, 1, 4),
           item("torchflower_seeds", 2), item("pitcher_pod", 2), item("sniffer_egg", 1)]
for n, e in (("plants", PLANTS), ("exotic", EXOTIC), ("ancient", ANCIENT)):
    write(DATA / f"faek_frost/loot_table/glacier/{n}.json", table(e))

silk = {"condition": "minecraft:match_tool", "predicate": {"predicates": {"minecraft:enchantments":
        [{"enchantments": "minecraft:silk_touch", "levels": {"min": 1}}]}}}
def modifier(name, block, tbl, chance):
    write(DATA / f"faek_frost/loot_modifiers/{name}.json", {"type": "neoforge:add_table", "table": "faek_frost:glacier/" + tbl,
        "conditions": [{"condition": "neoforge:loot_table_id", "loot_table_id": "minecraft:blocks/" + block},
                       {"condition": "minecraft:inverted", "term": silk},
                       {"condition": "minecraft:random_chance", "chance": chance}]})
MODS = [("ice_plants", "ice", "plants", 0.06), ("packed_ice_exotic", "packed_ice", "exotic", 0.10),
        ("blue_ice_ancient", "blue_ice", "ancient", 0.14)]
for m in MODS: modifier(*m)

# drowned of the frozen ocean stand in for ocean monuments (none generate without deep oceans)
write(DATA / "faek_frost/loot_table/glacier/drowned.json", table([item("prismarine_shard", 6, 1, 3), item("prismarine_crystals", 3, 1, 2)]))
write(DATA / "faek_frost/loot_modifiers/drowned_prismarine.json", {"type": "neoforge:add_table", "table": "faek_frost:glacier/drowned",
    "conditions": [{"condition": "neoforge:loot_table_id", "loot_table_id": "minecraft:entities/drowned"},
                   {"condition": "minecraft:random_chance", "chance": 0.2}]})
write(DATA / "neoforge/loot_modifiers/global_loot_modifiers.json", {"replace": False,
    "entries": ["faek_frost:" + m[0] for m in MODS] + ["faek_frost:drowned_prismarine"]})

# ------------------------------------------------------------------ recipes
def smelt(name, ing, out, kind="smelting", time=200):
    write(DATA / f"faek_frost/recipe/{name}.json", {"type": "minecraft:" + kind, "category": "misc", "ingredient": ing,
        "result": {"id": "minecraft:" + out}, "experience": 0.1, "cookingtime": time})
def shapeless(name, ings, out, count=1):
    write(DATA / f"faek_frost/recipe/{name}.json", {"type": "minecraft:crafting_shapeless", "category": "misc",
        "ingredients": [{"item": "minecraft:" + i} for i in ings], "result": {"id": "minecraft:" + out, "count": count}})
def shaped(name, pattern, key, out, count=1):
    write(DATA / f"faek_frost/recipe/{name}.json", {"type": "minecraft:crafting_shaped", "category": "misc", "pattern": pattern,
        "key": {k: {"item": "minecraft:" + v} for k, v in key.items()}, "result": {"id": "minecraft:" + out, "count": count}})

smelt("green_dye_from_needles", {"item": "minecraft:spruce_leaves"}, "green_dye")
smelt("green_dye_from_fern", {"item": "minecraft:fern"}, "green_dye")
shapeless("red_dye_from_sweet_berries", ["sweet_berries", "sweet_berries"], "red_dye")
shapeless("brown_dye_from_red_and_green", ["red_dye", "green_dye"], "brown_dye", 2)
shaped("pointed_dripstone_from_calcite", ["C", "C"], {"C": "calcite"}, "pointed_dripstone", 2)
shaped("red_sand_from_sand", ["SSS", "SDS", "SSS"], {"S": "sand", "D": "red_dye"}, "red_sand", 8)
shapeless("moss_from_fern", ["fern", "fern", "wheat_seeds", "bone_meal"], "moss_block")
print("preset entries", dict(used))
