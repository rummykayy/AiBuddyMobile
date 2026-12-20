# Buddy voice pilot

## Phone and robot

1. Isolate motor power for the audio test. Put the phone and ESP32 on the same private Wi-Fi network. Use the existing pairing.
2. In Buddy, open Pair → Already on Wi-Fi? → Discover Robot IP on Wi-Fi. Check the robot ID and select its address. Tap Connect WebSocket & Talk, then Start Talking.
3. In Talk → Audio, scroll to the top of the message history to find the controls. Select Robot Mic (Wi-Fi) and Robot Speaker (Wi-Fi). The listening indicator alone cannot identify which microphone is active. Check the input button says Speak via Robot Mic.
4. Select Local Qwen. For a test without web searches, disable “Live Date, Time & Web Search Grounding” in Settings. Even arithmetic questions can trigger Wikipedia searches when enabled. Android's standard speech recognition service can use a network even when Qwen runs locally. Verify offline recognition separately before promising fully offline use.
5. Say “Hey Buddy, what is two plus two?” close to the robot. Outside an active conversation, the wake word is required when enabled. Verify the recognized question, a Local Qwen response and an audible answer from the robot. Check that the response does not trigger another turn. Repeat after disconnecting and reconnecting Wi-Fi. Stop the session after testing.

## Observed Android pilot

For a multi-turn check, say “Hi Buddy” once and wait for “Yes, go ahead.” Ask “What is two plus two?” After the reply, ask “What is three plus three?” without repeating the wake word. Wait seven seconds and verify standby. Repeat with the second question starting five seconds after playback and ending after the six-second mark. Check that the trace shows two follow-ups and no unexpected session loss. Explicit standby must discard pending follow-ups.

In one live run the recognizer grouped multiple wake attempts into a single result and routed “badi” as a question. The updated parser treats consecutive wake words as one greeting. Short utterances still go through the audio noise checks.

On the updated ESP32 a six-second window was active at 5.75 s and closed at 6.41 s. The owner confirmed the spoken acknowledgement and the OLED return to standby. A later wake exposed a lost session. Android now reconnects on the specific session-loss error following robot status. Repeat several wake cycles on the updated app before release.

For the six-second build, say “Buddy” by itself. Expect “Yes, go ahead.” and an OLED change from STANDBY to LISTENING. During robot playback expect SPEAKING. Wait six seconds after playback without talking and check that STANDBY returns. The wake microphone continues streaming in standby. A lost phone session should show the network address or WIFI OFFLINE. MIC OFF means the robot is not streaming. The app sends only the remaining time in milliseconds in the `voice.window` message. The display expires locally if the closing message is lost.

The connected Android 15 phone ran Qwen 2.5 0.5B Q4_K_M. Both the model test and synthesized speech recognition test passed. During a live Wi-Fi turn, the phone recognized the arithmetic question without the wake word and ignored it. Repeating it with “Hey Buddy” triggered local inference with a Wikipedia lookup. The app logged “2 + 2 equals 4.”, 6,134 ms reply latency, 57,456 PCM bytes and 90 outgoing speaker frames. Transmission logs cannot establish sound quality or playback volume.

## Windows bench on this development computer

Run `admin-console/Talk-to-Buddy.cmd` with the phone session stopped. Press Enter, speak for up to four seconds and wait for playback. Enter q to exit. The optional first argument is the robot IP if local name resolution fails.

The launcher uses Python, Windows speech synthesis, Qwen weights from the project and two local tools installed under `%LOCALAPPDATA%\BuddyVoiceBench`. These tools are separate from the Android app. Whisper uses temporary WAV and transcript files. Questions and answers are printed in the terminal. Each turn is independent.

| Component | Version or file |
| --- | --- |
| Inference | llama.cpp b9999 Windows CPU x64, llama/llama-completion.exe |
| Recognition | whisper.cpp v1.9.2 Windows x64, whisper/Release/whisper-cli.exe |
| English speech model | whisper/ggml-tiny.en.bin |

The bench sends unencrypted speech over local Wi-Fi. Use it only on a trusted network. A successful frame count confirms transmission only. Record audible playback and correct recognition separately.
