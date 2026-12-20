# Buddy L298N wheel test

## Powered prototype check

After fitting 5V-EN the owner confirmed physical motion on a raised chassis. With the robot stationary, a brief BOOT press cleared the stop latch. Forward (300 ms), left and right (350 ms each), and Dance / Spin (640 ms) produced nonzero controller readings and returned to zero. The owner confirmed each movement. Dance is an alternating pivot, with no measured angle. USB samples missed part of the dance and the last Wi-Fi probe timed out. No encoder or current measurement was available.

STOP deliberately locks movement. Once the cause is resolved, verify the area is clear, keep the chassis secured and confirm the wheels are stationary. Press BOOT once while the stop is latched. Look for ESTOP CLEARED and wait for an updated status before issuing another command. Do not use RESET. If BOOT is pressed while already unlocked it may toggle the microphone.

## USB-only results on the prototype

The owner identified the newly fitted jumper as 5V-EN. Its position and the two supply voltages still need physical verification. With driver power disconnected the ESP32 reported both PWM channels configured, no stop latch, and no critical battery fault. The battery sensor is disabled, so this cannot verify the supply. During USB Forward both software PWM counters progressed from 56 to 215 and returned to zero by the 1.25 s sample. The first Wi-Fi sample for a 250 ms burst arrived after the burst ended. Neither test measures pin voltage or wheel movement.

USB Forward has a fixed 1 s duration. Use Wi-Fi for the 250 ms test.

## Before powering the driver

Disconnect power before changing connections. Secure the chassis with all shafts clear, keep leads out of the drivetrain and provide an independent way to disconnect motor power. Check the actual motor and module ratings before using a battery. Keep motor power isolated during flashing.

| L298N connection | Expected on this prototype |
| --- | --- |
| ENA, IN1, IN2 | GPIO 1, 2, 3 |
| ENB, IN3, IN4 | GPIO 12, 13, 21 |
| OUT1 and OUT2 | Left motor pair |
| OUT3 and OUT4 | Right motor pair |
| GND | Common ESP32, driver and motor supply return |
| Motor supply and logic supply | Verify both against the actual module schematic and motor ratings |

Identify the enable jumpers separately from any regulator jumper. For this PWM configuration, remove the ENA and ENB jumper caps before attaching GPIO control wires. Do not feed an externally driven enable voltage back into the ESP32. Confirm the combined stall current of the two motors on each channel is within the driver's tested limits. See [ST L298 pin descriptions](https://www.st.com/resource/en/datasheet/l298.pdf#page=4).

## Isolate the failure

1. With motor power isolated, use the diagnostic build and serial `status`. Record `pwm_ready`, `stop_latched`, `boot_held`, and `critical_battery`. Stop on any fault. Confirm the cause before clearing a safety stop.
2. Connect Buddy over Wi-Fi. In Talk → Drive, check the selected robot and motor output status. If it says unavailable, check firmware version and heartbeat delivery. No battery sensor means no charge estimate.
3. Only on a secured fixture, enable motor power and select 250 ms. Tap Forward once. Record the acknowledgement, left and right shaft movement, and whether both stop automatically. Cut power immediately if movement continues.
4. If the command is rejected, check the stop state, selected robot, and session. If accepted but stationary, have a technician check both supply rails under load, enable PWM and input polarity at the driver, then the differential voltage across each motor output pair. Isolate power before swapping leads or motors.
5. If only one side turns, compare the two channels. If power is correct and the signals arrive but the outputs remain inactive, isolate the driver from the motors for component testing. Do not compensate for a fault by increasing battery voltage.
6. Repeat for reverse, both turns, stop, reconnection and simultaneous audio playback. Record results before floor testing. Re-run the [sale gates](SALE_READINESS.md) before shipment.
