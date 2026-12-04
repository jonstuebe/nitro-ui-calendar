# nitro-ui-calendar

A NitroUI module (Nitro HybridObject) for calendars and events. Two parts:

- `package/`: the published npm package. Spec in `src/Calendar.nitro.ts`, public Promise API in `src/index.ts`, Swift in `ios/`, Kotlin in `android/` (package `com.margelo.nitro.nitroui.calendar`), Nitrogen output in `nitrogen/generated/` (committed and shipped).
- `example/`: a NitroUI app (created with `create-nitro-ui@0.3.0`) whose one screen calls the whole API. It depends on the package through `"nitro-ui-calendar": "file:../package"`.

## Regenerate Nitrogen

After changing the spec or `nitro.json`:

```sh
cd package
bun install
bun run specs        # nitrogen . --out nitrogen/generated
```

Commit `nitrogen/generated`. The C++ namespace is `nitroui::calendar`, the Swift/C++ module and Android library `NitroCalendar`; keep these package-specific so they can't clash with other modules or apps. Never edit generated files by hand.

## Typecheck

```sh
cd package && bun run typecheck
cd example && bun run typecheck
```

## Build the example

Bun copies `file:` dependencies, so after changing anything in `package/`, refresh the example's copy first:

```sh
cd example
rm -rf node_modules/nitro-ui-calendar && bun install   # also runs nitro-ui prepare
bun run nitro-ui ios --build-only
bun run nitro-ui android --build-only
```

Builds are large (about 13 GB). Remove the output when done: `example/.nitro/build`, `example/.nitro/android`, `example/android/app/build`, `example/android/.gradle`, `example/ios/build`, and `~/Library/Developer/Xcode/DerivedData/CalendarExample-*` (or `NitroUI-*`).

## Native setup

The example carries the setup the README documents: the three `NSCalendars*UsageDescription` keys in `example/ios/NitroUI/Info.plist`, and `READ_CALENDAR` / `WRITE_CALENDAR` in `example/android/app/src/main/AndroidManifest.xml`. Keep the README and the example in step.

## Release

`package/README.md` and `package/LICENSE` are copies of the root files: copy them again before publishing. Check the tarball with `cd package && npm pack --dry-run`.
