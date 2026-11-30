# Logo Generation

This directory contains generated PNG logos from the source SVG file.

## Files

- `logo-256x256.png` - Generated 256x256 PNG logo used by the application
- `logo-{size}x{size}.png` - Additional sizes (32x32, 64x64, 128x128, 512x512)
- `logo.svg` - Source SVG file (located in parent resources directory)

## Native application icons

Desktop packages use generated native icon containers:

- `presentation/packaging/macos/Gromozeka.icns`
- `presentation/packaging/windows/Gromozeka.ico`

Both are generated from `src/jvmMain/resources/logo.svg`. The macOS icon contains the standard
16–1024 px iconset produced with Inkscape and `iconutil`. The Windows icon contains
16, 32, 48, 64, 128, and 256 px images produced with Inkscape/ImageMagick.

The PNG files in this directory are the runtime window and tray assets. The native containers
provide the installed application icon and the application identity used by system notifications.
Regenerate all formats together when changing the source SVG so packaging and runtime UI continue
to use the same logo.

## Logo Concept

The logo features a lamp bulb design with interchangeable elements:

- **Base layer**: Orange head/bulb shape (always visible)
- **Tool layers**: Blue icons for different modes (search, code, etc.)
- **Philosophy**: Represents the "bright ideas" and multi-tool nature of Gromozeka

The SVG uses Inkscape layers that can be toggled on/off for different contexts:

- `base` - Main logo shape
- `search` - Magnifying glass icon
- `code` - Code brackets `< >` icon

Currently, the build generates a static PNG with only the base layer visible.