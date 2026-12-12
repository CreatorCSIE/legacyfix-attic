<h1 align="center">LegacyFix</h1>

![LegacyFix banner](/.github/img/banner.webp)

---

## This fork: legacyfix-attic

Fork of [betacraftuk/legacyfix](https://github.com/betacraftuk/legacyfix), maintained for the Attic launcher.

- **Branch discipline**: `v3` is a pure upstream mirror (ff-sync only, no custom commits). All fork work lives on the `attic` branch, rebased onto each upstream release it picks up.
- **Version naming**: `<upstream>-attic.<n>` (e.g. `26.10-attic.1`).
- **Fork additions**:
  - DeAWT window position fix (`Display.setLocation` in the `setParent` injected body).
  - LaunchWrapper injection is gated on the game actually launching through `net.minecraft.launchwrapper.Launch` (`sun.java.command`): a launchwrapper jar merely present on the classpath no longer short-circuits the whole direct patch matrix (worth an upstream PR).
  - Custom window title: `-Dlf.title=<title>` forces the window title under both DeAWT and native LWJGL (DeAWT's `getTitle` still reports the game's original title, so Forge version detection is unaffected).
  - Android-only compat switches (opt-in, for Pojav-family launchers — the desktop Attic launcher never sets these): `-Dlf.gl4esquad` (Tessellator de-triangulation fix for gl4es shadow triangles, structural fingerprint), `-Dlf.gl4esquadtable` (deterministic version-table variant for curated version sets, keyed on `lf.version`), `-Dlf.iconnoop` (no-op `Display.setIcon` for QCL's GLFW icon NPE). Also hardened: per-class redefinition so one unverifiable class can't kill the JVM.
  - Addon mechanism: run modular addon jars via `-Dlf.addons=<comma-separated jar paths or a directory>`; each jar declares its entry class in the `LegacyFix-Addon` manifest attribute (API: `uk.betacraft.legacyfix.addon.Addon`, isomorphic to Betacraft v1 addons).
  - First-party addons: `gamemodeswitch` (classic/indev creative mode injection — core logic ported from the Betacraft v1 launcher addon), `quitgame` (window close clears the running flag for a clean loop exit, then the JVM terminates so the launcher regains control — semantics ported from the Betacraft v1 QuitGame addon's quit button), `fullscreen` (fullscreen from game start, Betacraft v1 semantics — no mid-run display switch; **native LWJGL sessions only** — re-verified on a clean agent chain: under DeAWT no agent-side window operation reaches the game window (bounce-back / blank-frame / no-op across three attempts), so fullscreen there is launcher-side window management) — built as `legacyfix-addon-*.jar` alongside the agent.

---

## Downloads

### Stable releases
Go to Releases and download the [latest version of LegacyFix](https://github.com/betacraftuk/legacyfix/releases/latest).

### Nightly builds
Find the latest (topmost) run in the [Actions tab](https://github.com/betacraftuk/legacyfix/actions/workflows/gradle.yml).
Scroll down to the **Artifacts** section and download the zip file, in which you can find the LegacyFix jar.

Note: If you don't have a GitHub account, download the zip [here](https://nightly.link/betacraftuk/legacyfix/workflows/gradle/v3).

## Installation

### Forge
LegacyFix acts as a core mod. Depending on the game version:
* **For Minecraft 1.3 or older**: Follow [Other](#other).
* **For Minecraft 1.4 - 1.5**: Drop the `.jar` file into your `.minecraft/coremods` folder.
* **For Minecraft 1.6 or newer**: Drop the `.jar` file into your `.minecraft/mods` folder.

### Fabric
LegacyFix can be installed as a standard mod. Simply drop the `.jar` file into your `.minecraft/mods` folder.

All Fabric-based loaders (Legacy Fabric, Babric, Ornithe, etc.) are supported.

### Other
If you are playing Vanilla or using an older mod loader (like Risugami's ModLoader), you can run LegacyFix as a Java Agent.
* [Tutorial for Prism Launcher](docs/Prism%20Launcher.md)
* [Tutorial for MultiMC](docs/MultiMC.md)

*Note: If you're using the [Betacraft v2 Launcher](https://github.com/betacraftuk/betacraft-launcher/tree/v2), LegacyFix is included by default*

---

## Patches

### Proxy
- Online mode multiplayer auth
- Skins and capes (with [override support](docs/Skin%20overrides.md))
- Accurate version-specific assets and sounds

### Graphics
- `bitdepth`: Torn clouds on AMD GPUs
- `a1.1.1`: Gray screen crash in Alpha v1.1.1
- `intel`: Rendering bugs on Intel GPUs (b1.9 - 1.7.10)
- `screenshot`: Broken screenshots after resizing the game window

### Windowing
- `vsync`: Forces V-Sync
- `deawt`: Flipped colors on Apple Silicon Macs
- `classic-resize`: Fixes window resizing in Classic and early Indev

### Input & Audio
- `mouse`: Modernizes mouse input handling
- `mac-keyboard`: Backspace, arrow and function keys typing characters on macOS
- `indev-sound`: Restores missing sound in early Indev
- `disable-controllers`: Disables buggy controller support that freezes the startup screen

### Mod Compatibility
- `beta-forge`: Fixes Beta Forge (b1.7.3 - b1.8.1) crashing on Java 9+

### Misc
- `game-dir`: Isolates the game directory for ancient versions
- `java-modules`: Unlocks internal modules (required for Java 11+)
- `texture-pack-folder`: Fixes the broken "Open Texture Pack Folder" button on Mac/Linux

Information about additional settings can be found [here](docs/Additional%20settings.md).