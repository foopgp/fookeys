# fookeys

An Android application for technicians, for the advanced operations on the
security keys foopgp supports -- those foodjis may need done and does not do
itself.

First: bring a **Nitrokey 3** (every variant: NFC A or C, A mini) to the
latest stable firmware, or repair one left in its bootloader. The firmwares
travel inside the application; it has no network permission.

The pages:

- **Nitrokey 3**: the key plugged in, its state, and its update.
- **Configuration**, **About**, **What's new**: one under the other, a ring
  walked downwards, as in foodjis and foomms -- the language and the theme;
  the authors, the licences, the firmware's notice; each version's notes
  (`app/src/main/assets/changelogs/<language>/<code>-<version>-<date>.txt`).

fookeys talks to the key itself, over USB: an update cannot go over NFC, and
the key's bootloaders are not smart cards, which is all foodjis speaks to.
Plugging in a key in its normal mode does not open fookeys -- foodjis
answers to that --, only a key in one of its bootloaders does.

## Building

A JDK 17 or newer and the Android SDK (platform 36).

```sh
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug       # org.foopgp.fookeys.dev, debug key
./gradlew :app:bundleRelease       # for Google Play, with keystore.properties
```

A trial build takes a suffix: `-Ptry=d1` gives `0.1.0d1`.

## Licence

GPL-3.0-only.
