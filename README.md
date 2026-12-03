# Netra Camera

A burst-stacking camera app for Android (built for the Galaxy S23 FE).

Every photo is a burst of 4 to 12 full-resolution frames taken with the phone's
noise reduction and sharpening switched off. The app aligns the frames, merges
them to remove noise, then applies its own tone mapping and gentle sharpening.

- **PHOTO**: 6-frame HDR stack, highlights protected, shadows lifted
- **PORTRAIT**: stack + person detection + lens-style background blur (f/1.4 to f/8 slider)
- **NIGHT**: 12 longer frames merged and brightened
- **PRO**: manual ISO, shutter, focus, white balance, brightness
- **RAW**: also saves a DNG file for editing in Lightroom
- **TUNE**: detail, denoise, colour and shadow strength

Photos are saved to `DCIM/Netra`.

## Install

Download `Netra-Camera.apk` from the latest release and open it on the phone.

## Code

- `app/src/main/cpp/engine.cpp`: align, merge, denoise, tone map, sharpen, bokeh
- `app/src/main/java/com/harshith/netra/CameraController.kt`: Camera2 capture
- `app/src/main/java/com/harshith/netra/Processor.kt`: pipeline, portrait mask, saving
- `tools/`: desktop tests for the engine
