# Mock Buddy ESP32-S3 Robot (Dev & Compatibility Simulator)

**Simulated Test Double Only.** Replaces real ESP32-S3 hardware during local Phase 2/5 development.

## Run Locally
```powershell
pip install -r requirements.txt
python mock_buddy_robot.py --port 8765 --robot-id buddy-mock-s3-001
```

To simulate multiple paired robots simultaneously on your PC:
```powershell
python mock_buddy_robot.py --port 8765 --robot-id buddy-mock-s3-001
python mock_buddy_robot.py --port 8766 --robot-id buddy-mock-s3-002
```
