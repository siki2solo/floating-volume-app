# Floating Volume Real-Device QA Verification Matrix

Package ID: `com.example.floatingvolume`

Run these verification checks on physical Android hardware (at least one Android 13–15 Pixel/AOSP device and one aggressive OEM skin such as MIUI/HyperOS, OneUI, or ColorOS) before tagging a release.

## 1. Fresh Install & Denied Permissions
- [ ] **Clean Install (`coreRelease` and `fullRelease`)**: Launch cold; verify Guided Setup sheet appears once and clearly marks Overlay & Notifications as required while Battery, Write Settings, and Accessibility remain optional.
- [ ] **Denied Overlay**: Deny Display Over Other Apps; verify "Start Floating Service" displays Cause + Next Step message and routes cleanly to Android Settings.
- [ ] **Denied Notifications (Android 13+)**: Deny `POST_NOTIFICATIONS`; verify foreground warning banner explains why Android may kill the overlay and routes to App Notification settings.
- [ ] **Denied Accessibility**: Decline the Accessibility Privacy Notice dialog; confirm core slider, presets, EQ, sleep timer, widgets, and Tasker intents continue working without error.

## 2. Service Recovery, OEM Kill & Reboot
- [ ] **System / OEM Kill Recovery**: Force-stop via OEM battery saver or recent-apps swipe-away while active; verify service restarts when unlocked/reopened or flags `Stopped unexpectedly` in Home & Widget badges.
- [ ] **Reboot Recovery**: Enable *Auto-Start on Boot*, start the overlay, reboot the device, unlock lockscreen; confirm `BootReceiver` relaunches `FloatingVolumeService` once user unlocks.
- [ ] **Upgrade From Prior Version**: Install v6.1/v6.2, save custom presets, BT rules, and Quiet Hours, then `adb install -r` v6.3; verify all presets, rules, and `openCanonicalPrefs` keys survive intact.

## 3. Audio Routing, Bluetooth Disconnect & Headphone Guard
- [ ] **Bluetooth Disconnect**: Play music on BT headset with a custom BT Device Profile (75% + Bass EQ); turn off headset; verify audio pauses/restores cleanly to speaker preset without volume spike.
- [ ] **Headphone Safety Guard**: Set ceiling to 60%, connect wired/BT headphones, try raising media volume above 60%; verify clamp + `Headphone Guard` entry in Volume History + break reminder after continuous playback.

## 4. Home-Screen Widgets, DND Sync & Tasker Intents
- [ ] **Sleep Timer + Status Widget (3x1)**: Pin widget; tap `Start` → confirm countdown appears; tap `+15m` → confirm +15m extension; stop service → confirm badge transitions to `STOPPED`.
- [ ] **System Do Not Disturb Sync**: Enable DND Sync in More → Quiet Hours & DND; toggle Android Quick Settings DND ON → confirm target preset applies; toggle DND OFF → confirm previous preset restores.
- [ ] **Tasker Broadcast Intents**: Dispatch `com.example.floatingvolume.ACTION_TASKER_APPLY_PRESET` (`preset_id=stealth`) via `adb shell am broadcast` or Tasker; verify Volume History records trigger as `Tasker Intent`.

## 5. Edition Split, Backup Rollback & Accessibility Polish
- [ ] **Core vs Full Edition**: Confirm `coreRelease` APK stays compact (<10 MiB) and displays clear upgrade guidance if Chat/OCR/AI tools are tapped; confirm `fullRelease` runs Qwen3.5 / Gemma 4 / ML Kit OCR offline and deletes model files cleanly.
- [ ] **Safe Restore & Undo**: Export JSON, edit settings, restore JSON via Preview Dialog, verify `mcp_bearer_token` stays intact, tap `Undo Last Restore`, verify prior settings return cleanly.
- [ ] **TalkBack & Font Scaling**: Set system Font Size to Largest and Display Size to Large; verify Floating Mini Panel, Home, Customize, and Sliders remain readable with TalkBack focus announcements.
