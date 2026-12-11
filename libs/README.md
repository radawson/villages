# Local Dependencies

This directory is no longer used for vendored jars.

## CommandAPI 12.1.0

CommandAPI is resolved from Maven Central and shaded into the plugin jar:

```kotlin
implementation("dev.jorel:commandapi-paper-shade:12.1.0")
```

`commandapi-paper-shade` is the Paper (Mojang-mapped) artifact meant to be bundled.
`commandapi-bukkit-shade` was removed in CommandAPI 11.0.0.

12.1.0 is required for Paper 26.3. Older shaded builds (including 11.1.0 and 12.0.0)
do not match the `26.3` version string and refuse to enable.
