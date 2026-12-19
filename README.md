# fookeys

An Android application for technicians, for the advanced operations on the
security keys foopgp supports -- those foodjis may need done and does not do
itself.

First: bring a **Nitrokey 3** (every variant: NFC A or C, A mini) to the
latest stable firmware, or repair one left in its bootloader. The firmwares
travel inside the application; it has no network permission.

Then: change the Admin PIN of an **OpenPGP card** (a Nitrokey 3, a YubiKey or
another), and the flags that make it wait for a touch.

Four pages side by side, a ring walked left and right, listed in the menu:

- **Home**: what the application does, and a button to each of the others.
- **OpenPGP Card Application**: the Admin PIN, verified or changed (the new one
  is eight digits); the User Interaction Flags (DO D6, D7 and D8 of the OpenPGP
  card specification 3.4), read and set to off, on or
  permanent. A card that wants its PINs derived (KDF, DO F9) is read only.
- **Nitrokey 3**: the key plugged in, its state, and its update.
- **Configuration**.

Under the last:

- **Configuration**, **About**, **What's new**: one under the other, a ring
  walked downwards, as in foodjis and foomms -- the language and the theme;
  the authors, the licences, the firmware's notice; each version's notes
  (`app/src/main/assets/changelogs/<language>/<code>-<version>-<date>.txt`).

fookeys talks to the key itself, over USB: an update cannot go over NFC, and
the key's bootloaders are not smart cards, which is all foodjis speaks to. The
OpenPGP card is spoken to over USB as well (CCID), never over NFC.
Plugging in a key in its normal mode does not open fookeys -- foodjis
answers to that --, only a key in one of its bootloaders does.

## Building

A JDK 17 or newer and the Android SDK (platform 36).

```sh
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug       # org.foopgp.fookeys.dev, debug key
./gradlew :app:bundleRelease       # for Google Play, with keystore.properties
```

A trial build takes a suffix: `-Ptry=d1` gives `0.2.0d1`.

## Licence

GPL-3.0-only.
