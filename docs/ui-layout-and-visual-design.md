# GeoCam UI Layout and Visual Design Proposal

## Goal

Improve the camera screen's readability and control reach without obscuring
the camera preview or changing capture behavior. This is a design proposal
based on the current `activity_main.xml` and `MainActivity` implementation;
it does not claim that a visual redesign has been user-tested.

The current screen combines a full-screen preview with GPS/flash/menu controls
at the top, a five-line location card and satellite thumbnail above the
bottom bar, and a centered shutter with a recent-photo thumbnail. The
recommendations below preserve that recognizable structure while reducing
visual competition and making states and touch targets clearer.

## Recommended screen hierarchy

```text
┌─────────────────────────────────────┐
│ [ GPS accuracy / READY ]  [flash] [⋮]│  Primary status and camera actions
│                                     │
│                                     │
│          Live camera preview        │
│                                     │
│                   [zoom/exposure HUD]│
│                                     │
│ [map]  City / short address     [⌄] │  Compact, collapsible location card
│           [Coordinates • time]      │  Secondary detail, optionally expanded
│       [recent photo] [ shutter ]     │  Capture action remains prominent
└─────────────────────────────────────┘
```

The sketch is conceptual, not a pixel-perfect specification. Keep overlays
anchored to safe areas and make the location card and bottom controls avoid
the device gesture-navigation area.

## Suggested improvements

### 1. Reduce overlay competition with the preview

- Keep the shutter as the strongest visual element and preserve its centered,
  bottom position.
- Present location details as one compact card rather than five equally
  prominent rows. Show city/short address first; place coordinates and
  timestamp in a secondary line or reveal them through an expand/collapse
  affordance.
- Keep the map thumbnail as a supporting element. Consider reducing its
  current 96 dp square size to about 64–72 dp so the text has more room while
  the card takes less vertical space. Verify that the map remains useful at
  that size.
- Allow the location card to collapse to a one-line summary. Do not cover
  important preview content with a permanently expanded overlay.
- Use a subtle dark scrim behind text, rather than opaque panels; check text
  contrast over both bright and dark camera scenes.

### 2. Make GPS state immediately understandable

- Use a concise label such as `GPS • READY ±8 m`, `GPS • ACQUIRING`, or
  `GPS • LOW ACCURACY ±24 m` rather than relying on a color change or a long
  sentence.
- Pair state color with text and, where useful, a small icon. Suggested
  semantic colors: green for ready, amber for acquiring/accuracy warning,
  red for blocked/error, and neutral for unknown. Never communicate readiness
  by color alone.
- Give a clear reason when capture is disabled, including mock-location
  blocking, missing permission, or inadequate accuracy.
- Keep the GPS status on the upper-left, where it is visible without competing
  with the shutter. Confirm it does not collide with the system status bar or
  display cutouts.

### 3. Improve control reach and touch feedback

- Increase flash and overflow controls from their current 42 × 40 dp boxes to
  at least 48 × 48 dp touch targets, even if the visible icon remains smaller.
- Keep flash and menu grouped at the top-right with consistent spacing and
  icon treatment. Replace text glyphs (`⚡`, `⋮`) with consistent vector or
  Material icons so appearance is stable across fonts and devices.
- Give the recent-photo thumbnail an explicit content description and a
  sufficiently large hit target. Retain the circular image treatment if it
  matches the shutter visual language.
- Add accessible labels and state descriptions for flash, gallery, GPS
  status, and shutter. Preserve visible focus/pressed feedback and ensure
  controls can be used without gestures.

### 4. Establish a coherent color and typography system

- Replace scattered hard-coded hex values with named color resources for
  preview scrim, surface, primary text, secondary text, accent, and semantic
  GPS states.
- Keep the screen dark to preserve the camera-preview focus. Use one accent
  color for the ready/capture emphasis, and use semantic warning/error colors
  only for status.
- Check foreground/background contrast for text over the preview and in all
  status states. Prefer stable scrim opacity behind text to adding text
  shadows everywhere.
- Use a small type scale: prominent GPS state and city title, normal
  secondary detail, and a limited caption size for map/source labels. Avoid
  shrinking important coordinates below comfortable reading size.
- Respect system font scaling; do not constrain essential status or address
  text to a single line if larger accessibility fonts would truncate it.

### 5. Make the layout adapt to real devices

- Replace fixed top/bottom margins as the only positioning strategy with
  proper system-bar and gesture insets. Keep all actions clear of notches,
  cutouts, and navigation handles.
- Support narrow phones, short screens, landscape, and split-screen. The
  current 96 dp location row and 76 dp shutter may leave too little preview
  area on short devices; use constraints and an expandable card instead of
  forcing all details to remain visible.
- For landscape, consider a side-aligned control rail and a narrower
  location card so the preview remains wide.
- Use `ConstraintLayout` or a small number of well-defined containers with
  dimensions from resources. Avoid nesting additional layouts solely for
  decorative effects.

## Screen-specific recommendations

| Area | Current treatment | Recommendation |
| --- | --- | --- |
| Top bar | GPS chip at left; flash and overflow buttons at right | Retain positions, standardize button backgrounds/icons, increase touch targets, and clearly label GPS state. |
| Location overlay | 96 dp map plus five text rows in a bottom card | Default to compact city/address and one secondary detail row; expand for coordinates, timestamp, and note. |
| Shutter | Centered circular 76 dp button | Keep centered and visually dominant; retain a clear disabled/loading state and accessible description. |
| Recent photo | 56 dp circular thumbnail left of shutter | Keep as a gallery shortcut; ensure a 48 dp+ touch target, content description, and pressed feedback. |
| Gesture HUD | Temporary centered text | Keep transient, but position it where it does not cover GPS status or expanded location details. Use readable scrim and avoid showing numeric-only states without labels. |
| Debug label | Hidden map diagnostic text | Keep hidden in production; expose only through an intentional developer/debug setting. |

## Implementation approach

1. **Agree on a compact/expanded location-card behavior.** This is the main
   product decision because it changes how much location information is
   visible by default. Keep the existing content available in the expanded
   state.
2. **Create named color, spacing, and typography resources.** Preserve the
   current dark camera-first aesthetic and semantic GPS states.
3. **Adjust control dimensions and accessibility metadata.** Keep control
   placement stable while improving touch size and icon consistency.
4. **Rework the location card and safe-area constraints.** Validate short,
   narrow, landscape, and large-font layouts.
5. **Capture screenshots on representative devices and iterate.** Review
   bright/dark preview scenes and every GPS state before rollout.

Avoid introducing a new UI framework or visual dependency just for this
redesign. Existing XML layouts and AndroidX/Material dependencies are adequate
for an incremental pass.

## Validation checklist for a future UI implementation

- No button or label overlaps system bars, cutouts, gesture navigation, or
  another control.
- Flash/menu touch targets are at least 48 × 48 dp; shutter remains easy to
  reach and the recent-photo shortcut is discoverable.
- GPS ready, acquiring, low-accuracy, permission-denied, and mock-blocked
  states are distinguishable without relying on color alone.
- Text over bright and dark camera scenes remains legible; larger system font
  settings do not hide the shutter or essential status.
- Compact and expanded location-card states preserve access to all information
  that is currently shown.
- Test at minimum on a narrow phone, a short phone, a device with a display
  cutout, landscape, and large font/display scaling.
- Compare screenshots and perform a short usability review before treating
  the visual recommendations as final.
