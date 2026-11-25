---
name: android-ui-ux-reskin
description: >-
  Specialized Android UI/UX, Figma-to-Code, and App Reskin runbook for dev-ui.
  Activate when building new Android screens from Figma MCP, reskinning existing
  XML/Compose layouts without breaking ViewModel bindings, or filling in missing
  UI states (Loading, Empty, Error, Dark Mode, Edge-to-Edge).
---

# Android UI/UX & Safe Reskin Runbook

Follow this runbook whenever implementing or reskinning Android UI screens.

## 1. Token-Efficient Figma MCP Extraction
1. **Batch Schema Reads:** Read required Figma MCP tool schemas (`get_metadata.json`, `get_node.json`, `get_screenshot.json`) in **one turn**.
2. **Targeted Node Queries Only:**
   - Never call `get_document` or `get_node` on the root canvas (`0:1`).
   - Normalize node IDs (`124-582` -> `124:582`) and query only the assigned screen frame(s).
   - Use `convert_svg_to_android_drawable` for vector icons instead of raster PNGs whenever possible.
   - Delete any temporary screenshot files (`build/figma_tmp/`) before finishing.

## 2. Safe Reskinning Protocol (Zero-Regression on Existing Code)
When reskinning an existing Activity, Fragment, or Composable:
1. **Preserve All Functional Hooks:**
   - Keep every existing `@+id/` in XML layouts, `<data>` variable names in DataBinding, and `UiState` / `UiEvent` parameters in Compose 100% intact so `ViewModel` and click listeners never break.
   - Only replace visual attributes: background drawables, color tokens (`@color/`), typography (`@style/` / `TextStyle`), paddings/margins, corner radii, and vector icons (`@drawable/`).
2. **Localized Strings Safety:**
   - Do not delete existing `@string/` keys referenced by Kotlin code. Update display values or add new keys cleanly.

## 3. Android UI/UX & Material 3 Polish Checklist
When Figma omits edge states or system bars, apply these Android standards:
- **Touch Targets:** Ensure clickable icons/buttons have minimum `48dp x 48dp` hit areas (`minWidth`/`minHeight` or `padding`).
- **Text Overflow & Localization:** Use `ellipsize="end"`, `maxLines`, and flexible `0dp` constraints in `ConstraintLayout` so long translated strings (e.g. German/Spanish/Vietnamese) never clip or overlap buttons.
- **Complete UI States:** Ensure Loading, Content, Empty, and Error visual states are handled cleanly without layout jumps.
- **Contrast & Theme Tokens:** Route colors through `res/values/colors.xml` or Compose `MaterialTheme.colorScheme` rather than hardcoded hex literals inside layouts.
