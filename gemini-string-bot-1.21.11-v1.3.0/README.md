# Gemini String Bot v1.3.0 (Minecraft 1.21.11 Fabric)

## What's New in v1.3.0
- **Auto-drop string when inventory is full:** Instead of stopping while you still have string, the bot smoothly turns toward the clearest open direction in the hallway, throws out a stack of string to free space, and continues trading. Once there is no more string left to drop, it compacts any remaining emeralds into emerald blocks and stops cleanly.
- **Smooth movement & camera turning:** Added line-of-sight path smoothing (string pulling with full hitbox clearance around crafting tables and floor chests), continuous waypoint transitions without stopping every block, overshoot protection on final booth tiles, and smooth yaw/pitch interpolation.

## Commands
- `/stringbot start` — Scan hallway and start trading
- `/stringbot stop` — Stop immediately
- `/stringbot reset` — Full state & timer reset + rescan
- `/stringbot status` — Show ready villagers, next restock countdown, inventory counts, trades, and dropped string
- `/stringbot rescan` — Re-scan chests, crafting table, and fishermen
