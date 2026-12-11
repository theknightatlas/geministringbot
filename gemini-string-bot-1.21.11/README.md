# Gemini String Bot (Minecraft 1.21.11 Fabric)

Client-side Fabric mod built for hallway string-to-emerald Fisherman trading setups.

## Features
- **Auto-scans your hallway:** Finds floor-recessed string double chests, the crafting table, and all reachable Fisherman villagers sorted cleanly down the hall (ignoring backup villagers behind closed walls).
- **Safe hallway pathfinding:** Routes strictly on solid walkway blocks, walking around the crafting table and never stepping into the water or onto recessed chests.
- **String restocking:** Fills your inventory from the chests (leaving 1 slot open for incoming emeralds so items never spill).
- **Automated trading:** Walks down the Fisherman row trading string for emeralds until out of string, then refills and continues.
- **Auto-crafting:** Every time 9 stacks (576) of emeralds are collected, walks to the crafting table and crafts them into a stack of 64 emerald blocks, continuing until your inventory is filled with emerald blocks.
- **Restock loop:** When all villagers are locked, pauses briefly and sweeps through every villager again until one restocks.
- **Auto-eat:** Automatically eats food from your hotbar when hunger drops to 16 or below.

## Build via GitHub Actions
1. Create a new GitHub repo and upload all extracted files directly at the repo root (including `.github/workflows/build.yml`).
2. Open the **Actions** tab and wait ~1 minute for **Build Fabric Mod** to finish.
3. Download the `gemini-string-bot-1.21.11` artifact, unzip it, and place `gemini-string-bot-1.0.0.jar` in `.minecraft/mods/` alongside Fabric API `0.141.7+1.21.11`.

## Commands
- `/stringbot start` — Scan the hallway and start trading
- `/stringbot stop` — Stop immediately and release all keys
- `/stringbot status` — Show current state, string/emerald/block counts, and total trades
- `/stringbot rescan` — Re-scan chests, crafting table, and villagers
