# Buddy release decision

**Hold sales.** The Android phone handles AI and robot sessions. The ESP32-S3 controls motion, sound and the display. A successful phone build or simulated session cannot establish how the assembled robot behaves.

## Prototype configuration

The supplied Mermaid diagram and sketch agree on microphone 4/5/6, speaker 7/10/11, display 8/9, motor channels 1/2/3 and 12/13/21, sonar 18/38, battery 14 and BOOT 0. The sketch uses 100 kHz I²C. Update the 400 kHz drawing before assembly handoff. Sonar and battery ADC are disabled by default. Leave obstacle protection and battery reporting out of sales claims until enabled and verified on production units.

## Stop and recovery acceptance tests

Use a restrained fixture with wheels clear and independent motor power isolation. Record firmware revision, phone, app version, command log, enable-pin traces and video. Have a hardware reviewer establish acceptable stopping times and distances before powered trials.

1. Queue moves over both BLE and Wi-Fi. Stop during acceleration and during a pending turn. Repeat with the queue full. Verify both motor enables go inactive and no old move runs.
2. Press BOOT while moving, including within 250 ms of an idle press. Hold it and issue another move. Verify the robot stays stopped. Check idle, disconnect, reconnect and new session commands cannot clear the stop.
3. With the area clear, release BOOT and press again after debounce, or use authenticated BLE session control with `estop_reset`. Verify reset alone causes no movement. A fresh command should work. Check reset is blocked during firmware updates and critical battery lockout.
4. Repeat under audio and display load. Cut network connectivity mid-command. Measure worst-case response, including heartbeat timeout. Verify brownout and restart never cause unintended movement. The software button is not an independent power cutoff.
5. Check that the phone visibly reports rejection and explains recovery. Verify the idle microphone toggle does not surprise users after a stop. Review this dual-use button design before shipping.

## Before taking orders

- Identify sales countries, age group and whether the offer includes a battery, charger or kit. Obtain a product safety and compliance review covering the actual enclosure, drivetrain, charging, radio and intended use. Record applicable test reports and labels.
- Verify unique device credentials, owner transfer, unauthorized command rejection, update authentication and recovery. Check that production builds contain no shared development credentials.
- Run the [phone pilot](LOCAL_PILOT_RUNBOOK.md) and [release checklist](../play-store/RELEASE_CHECKLIST.md) using a signed build. Test first setup, voice, offline use, interrupted updates, cloud outages, account deletion and factory reset.
- Confirm distribution rights for models, voices, dependencies and branding. Publish accurate privacy and support information. Document cloud costs, returns, warranty, replacement parts and update support.
- Keep a per-unit record of hardware revision, firmware, pairing, audio, display, motor direction, stop tests and inspector sign-off. Block shipment on any failed test.
