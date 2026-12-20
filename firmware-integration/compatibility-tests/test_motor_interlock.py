"""Source contract checks only. Physical tests are in docs/testing/SALE_READINESS.md."""
from pathlib import Path


SKETCH = (
    Path(__file__).resolve().parents[1]
    / "esp32-integration"
    / "buddy_esp32s3_bridge.ino"
).read_text(encoding="utf-8")


def test_stop_drops_backlog_and_ordinary_stop_preserves_latch():
    stop = SKETCH.split("static void stopCarMotors(bool latchSafety) {")[1].split("\n}")[0]
    assert "xQueueReset(motorCmdQueue)" in stop
    assert "if (latchSafety) safetyStopLatched = true;" in stop
    assert "safetyStopLatched = latchSafety" not in stop


def test_only_explicit_resets_clear_latch_after_initialization():
    assert SKETCH.count("safetyStopLatched = false;") == 3
    for start in ('strcmp(action, "estop_reset")', "else if (safetyStopLatched) {"):
        reset = SKETCH.split(start, 1)[1].split("setOledBanner", 1)[0]
        assert "!buddyCritBattLatched" in reset
        assert "!buddyOtaInProgress" in reset
        assert "safetyStopLatched = false;" in reset


def test_motion_checked_at_enqueue_and_execution():
    enqueue = SKETCH.rsplit("bool onBuddyAllowlistedCommand(", 1)[1].split("xQueueSend(", 1)[0]
    execute = SKETCH.rsplit("static void executeMotorCommandNow(", 1)[1].split('strcmp(action, "forward")', 1)[0]
    for phase in (enqueue, execute):
        assert "safetyStopLatched ||" in phase
        assert "digitalRead(BUDDY_BOOT_BTN_PIN) == LOW" in phase
    assert "if (!onBuddyAllowlistedCommand(action, doc[" in SKETCH
    assert "const bool accepted = onBuddyAllowlistedCommand(" in SKETCH
    assert 'ack["status"] = accepted ? "ok" : "rejected"' in SKETCH


def test_both_pwm_channels_required_before_motion():
    assert "motorPwmReady = leftReady && rightReady;" in SKETCH
    assert "buddyOtaInProgress || !motorPwmReady" in SKETCH
    assert 'hb["motor_pwm_ready"] = motorPwmReady;' in SKETCH


def test_no_auto_adoption_of_unrelated_phone():
    assert "activePhoneClientNum != num || activeSessionId != sessionId" in SKETCH
    assert "Auto-adopted phone" not in SKETCH
    assert 'if (BUDDY_WS_AUTH_TOKEN[0] != 0 || strcmp(msgType, "ota.update") == 0)' in SKETCH
