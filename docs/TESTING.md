# SoundMesh 1.1 device test

This is an installable test build, not a physical-device certification. CI validates
compilation, clock/protocol behavior and service lifetime. These hardware checks
are still pending. Record phone model, Android version, network and audio route.

## Install and baseline

1. Install the build's APK on every test phone (SoundMesh-1.2.0.apk, versionCode 3, for
   the pairing build; 1.2 does not talk to 1.1). The launcher says SoundMesh Test;
   its separate `.test` app ID keeps the existing SoundMesh installation intact.
2. Stop any older SoundMesh instance so it does not compete for the same UDP ports.
3. Put two phones on the same Wi-Fi or hotspot. Avoid guest/client-isolated networks.
4. Choose Master on phone A and Speaker on phone B. Use the displayed master IP
   if discovery does not connect automatically. Choose Party Beats, then Play.
5. Check sound and volume changes, then add a third speaker if available.

## Timing and reconnection

- Run Auto-Sync. The network buffer changes without claiming acoustic phase lock.
- Compare nearby speakers for echo; use local delay trim to compensate for device output.
- Listen for ten minutes. Record interruptions, drift and selected latency mode.
- Stop the master from its notification, reopen and start Party Beats again. Speaker
  should reconnect and accept new sequence numbers instead of remaining silent.
- Disable master Wi-Fi for >8 seconds. Speaker should report master unavailable;
  restore the same connection and check automatic recovery.
- A manually selected master IP should not switch to another active master.

## Capture and background

- On Android 10+, choose System Audio, Grant Access, approve capture, then Play.
  Start audio in a source app that permits playback capture. Some apps prevent it.
- Press Home or recreate/rotate the app; playback should continue while consent remains.
- Try screen off. New Android versions may revoke projection on lock; if that happens,
  SoundMesh should pause and show that fresh capture access is needed, not stream silence.
- Revoke capture in Android's capture indicator/Quick Settings. Reopen SoundMesh;
  verify stopped playback and grant fresh consent before restarting.
- Switch between System Audio, Microphone and Party Beats. Previous captures must stop.
- Deny microphone permission: an actionable status should replace a crash or fake playback.
- Test microphone background behavior at low volume to avoid acoustic feedback.

## Bluetooth and cleanup

- Route a speaker phone to its paired Bluetooth accessory using Android's output controls.
  Verify sound and adjust delay trim; Bluetooth latency is device dependent.
- Use notification Stop on every phone. Audio and the persistent notification should end.
- Reopen the app after Stop and check that Start SoundMesh establishes a fresh session.

## Pairing and LAN security (1.2)

- Fresh install on master and speaker. The speaker shows "Pair with a master" and
  stays silent until a code is entered; Master > Pair Satellite Speakers shows a code.
- Enter the code on the speaker (try lower case and without dashes). It should connect
  within about 4 seconds (it waits for the master's ping that answers its join
  challenge) and play. Note any change in sync/echo versus 1.1 at the same latency mode.
- Enter a wrong code: the speaker should say the pairing code does not match and
  never play. Fix the code and confirm it connects without restarting.
- With a paired mesh playing, tap New code on the master and confirm: all speakers drop.
  Re-enter the new code on each and confirm they come back.
- Run a 1.1 build as master next to a 1.2 speaker: the speaker should report an older
  SoundMesh. Run a 1.1 speaker with a 1.2 master: the 1.1 speaker should never play.
- Two 1.2 masters with different codes on one Wi-Fi: each speaker plays only from its own.
- Reboot master and speaker; both should keep their codes and reconnect on their own.
- Play for 10+ minutes with both phones' screens off and listen for periodic dropouts
  about every 1.5 s (when the master sends pings). There should be none; if there are,
  note the Wi-Fi router model, because multicast audio and unicast control are reordered.
- Kill and reopen the app on the master while a speaker plays: the speaker should come
  back without re-entering the code or restarting.
- Optional: set a speaker's clock 15+ minutes off with automatic time off; it should
  report the clock problem instead of playing. Restore automatic time afterwards.

### Results to send back

Phone models/Android versions; audio source; Wi-Fi or hotspot; speaker count;
latency mode/trim; what failed and approximate time. A short screen recording or
exact error text helps identify capture, transport or audio-route failures.
