# Gemini String Bot v1.1.0 (Minecraft 1.21.11 Fabric)

## What's New in v1.1.0
- **Per-villager restock timers from chat:** Reads restock countdowns sent by villager optimization plugins in chat/actionbar (supports `2m 59s`, `3 minutes`, `02:58`, `180s`, etc.) with a 3-minute default fallback. After finishing a cycle, waits quietly for Villager #1's timer to finish, then Villager #2's, and so on with a live countdown on your action bar.
- **Instant movement-key auto-stop:** Physically pressing W, A, S, D, Space, or Shift immediately stops the bot (ignored while typing in chat).
- **Strict line-of-sight checks:** Raycasts from every candidate walkway tile before scanning or walking to a villager, eliminating attempts to trade through walls, pillars, or dividers.

## Commands
- `/stringbot start` — Scan hallway and start trading
- `/stringbot stop` — Stop immediately
- `/stringbot status` — Show ready villagers, next restock countdown, inventory counts, and trades
- `/stringbot rescan` — Re-scan chests, crafting table, and visible fishermen
