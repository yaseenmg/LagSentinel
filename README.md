# LagSentinel

A diagnostic mod for Minecraft that finds the **likely causes of lag** in a modpack — the specific mod,
thread and resource — with evidence and explicit uncertainty. Author: **yaseen_mg**. License: MIT.

## What it does

- Hitch / stall / freeze attribution to the responsible mod
- Static mod-conflict detection (Mixins, resources, recipes, tags, access transformers, version ranges)
- Explosion incidents, capacity verdicts, crash-report analysis
- Disk I/O and memory-pressure monitoring, entity lifecycle monitoring
- Self-protection and two purpose-specific journals

See the README on each branch for the full feature list of that version.

## Versions

Each loader + Minecraft version lives in its own branch, named `loader-minecraftVersion`. Switch branch to get that source.

| Loader | Minecraft | Mod version | Branch |
|---|---|---|---|
| fabric | 1.20.1 | 1.0.3 | [`fabric-1.20.1`](../../tree/fabric-1.20.1) |
| fabric | 1.21.1 | 1.0.3 | [`fabric-1.21.1`](../../tree/fabric-1.21.1) |
| fabric | 26.1.2 | 1.0.3 | [`fabric-26.1.2`](../../tree/fabric-26.1.2) |
| fabric | 26.2 | 1.0.3 | [`fabric-26.2`](../../tree/fabric-26.2) |
| fabric | 26.3 | 1.0.3 | [`fabric-26.3`](../../tree/fabric-26.3) |
| forge | 1.20.1 | 1.0.2 | [`forge-1.20.1`](../../tree/forge-1.20.1) |
| forge | 1.21.1 | 1.0.2 | [`forge-1.21.1`](../../tree/forge-1.21.1) |
| forge | 26.1.2 | 1.0.2 | [`forge-26.1.2`](../../tree/forge-26.1.2) |
| forge | 26.2 | 1.0.2 | [`forge-26.2`](../../tree/forge-26.2) |
| forge | 26.3 | 1.0.2 | [`forge-26.3`](../../tree/forge-26.3) |
| neoforge | 1.21.1 | 1.0.2 | [`neoforge-1.21.1`](../../tree/neoforge-1.21.1) |
| neoforge | 1.21.11 | 1.0.2 | [`neoforge-1.21.11`](../../tree/neoforge-1.21.11) |
| neoforge | 26.1.2 | 1.0.2 | [`neoforge-26.1.2`](../../tree/neoforge-26.1.2) |
| neoforge | 26.2 | 1.0.2 | [`neoforge-26.2`](../../tree/neoforge-26.2) |
| neoforge | 26.3 | 1.0.2 | [`neoforge-26.3`](../../tree/neoforge-26.3) |

Build: `./gradlew build` on the branch you need (see `VERIFICATION.md` and `CHANGELOG.md` there).
