# CustomMobHighlight standalone addon

## Why an addon instead of rebuilding devoniandoogan itself

Decompiling `Devonian.class` (the base mod) shows it exposes one public method that any
third-party mod can call to register a feature:

```kotlin
Devonian.addFeatureInstance(someFeature)
```

That's exactly how devoniandoogan itself plugs into Devonian. So instead of decompiling
and patching devoniandoogan's whole 1.2.0 jar — real work, and mixins in particular are
fragile to round-trip through a decompiler — this is a second, tiny mod that calls that
same method with `CustomMobHighlight`. It runs alongside `devonian.jar` and never touches
devoniandoogan's code at all.

## What's in this folder

- `CustomMobHighlight.kt` — the ported feature, now checked line-for-line against
  Devonian's real decompiled bytecode (see the file's header comment for the exact list
  of fixes made against revision 2's guesses).
- `CmbAddonInit.kt` — registers it into Devonian on client init.
- `build.gradle`, `settings.gradle`, `gradle.properties` — a working Fabric Loom + Kotlin
  project. Loom 1.17.19, Kotlin 2.4.10, Fabric API 0.155.2+26.2, Fabric Language Kotlin
  1.13.13+kotlin.2.4.10, Fabric Loader 0.19.3, targeting Java 25 / MC 26.2.
- `fabric.mod.json` — depends on `devonian` (`>=1.28.9`), `fabric-api`,
  `fabric-language-kotlin`.
- The build resolves Devonian 1.28.9 for Minecraft 26.2 from Modrinth.
- `gradlew` / `gradle/wrapper/` — a generated Gradle 9.7.0 wrapper (needed to run at all
  on JDK 25; see below).

## Things that turned out different from the original plan — read this if you touch build.gradle

1. **No mappings, at all — not Yarn, not `loom.officialMojangMappings()`.** MC 26.2's
   client jar ships completely unobfuscated (Mojang dropped obfuscation starting with
   25w46a — verified directly: the raw `client.jar` already contains real classes like
   `net/minecraft/world/entity/LivingEntity.class`, and Mojang's own version manifest for
   26.2 has no `client_mappings`/`server_mappings` entries at all, unlike e.g. 1.20.4).
   Neither Yarn nor Fabric's Intermediary have any published builds past `1.21.11` either
   — the whole classic remap pipeline just doesn't apply to this MC version. Fabric Loom
   has a dedicated no-remap mode for exactly this (confirmed against Loom's own
   `UnobfFabricAPITest` / `minimalBaseNoRemap` test fixtures): use the plugin id
   `net.fabricmc.fabric-loom` (not the legacy bare `fabric-loom` id), declare the
   `minecraft` dependency, and omit `mappings` entirely.
2. **`implementation`, not `modImplementation`.** The no-remap plugin doesn't register a
   separate "mod" dependency configuration (that machinery exists specifically to remap
   between named/intermediary namespaces — meaningless when nothing's obfuscated). Fabric
   Loader still discovers each dependency's `fabric.mod.json` off the classpath fine.
3. **Loom version bumped from the `1.9-SNAPSHOT` placeholder to `1.17.19`** (the current
   stable release) — 1.9 predates unobfuscated-MC support and can't even parse MC
   26.2's Java 25 class files (ASM version too old).
4. **Toolchain:** this sandbox had no JDK or Gradle preinstalled, so both were fetched
   standalone (no root needed): Temurin JDK 25 from Adoptium, and Gradle 9.7.0 (needed
   because Gradle 8.x's bundled Groovy/ASM can't run on a JDK 25 host — fails with
   `Unsupported class file major version 69`).

## Build

```
./gradlew build
```

Output: `build/libs/cmb-addon-1.0.0+mc26.2.jar`.
Jar manifest carries `Fabric-Mapping-Namespace: official`, matching what Loom's no-remap
mode is supposed to produce.

## Install

Place `cmb-addon-1.0.0+mc26.2.jar` in the `mods/` folder of your Minecraft 26.2
Fabric instance along with Fabric API for 26.2, Fabric Language Kotlin, and
[Devonian 1.28.9 for Minecraft 26.2](https://modrinth.com/mod/devonian/version/MctyDXdg). Devonian also requires the
[Hypixel Mod API](https://modrinth.com/mod/hypixel-mod-api/version/9AogwMDM).
Use Java 25 and Fabric Loader 0.19.3 or newer.

Run `/dv cmb help` in game to check that the addon registered its commands.
