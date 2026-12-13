"""Integration tests: idempotent memory sync, conflicts, and deletion propagation."""

from __future__ import annotations

import httpx
import pytest

from conftest import pair_test_robot, register_user


@pytest.mark.asyncio
async def test_idempotent_memory_sync_replays_cleanly(client: httpx.AsyncClient):
    user = await register_user(client, "sync_idem@example.com")
    tok = user["access_token"]
    robot = await pair_test_robot(client, tok, "esp32-sync-1")

    sync_payload = {
        "mutations": [
            {
                "mutation_id": "mut-unique-001",
                "memory_id": "mem-sync-001",
                "robot_id": robot["robot_id"],
                "category": "USER_PREFERENCE",
                "content": "Voice speed: normal",
                "summary": "Voice speed",
                "importance": 3,
                "version": 1,
            }
        ]
    }

    first = await client.post(
        "/api/v1/memory/sync",
        headers={"Authorization": f"Bearer {tok}"},
        json=sync_payload,
    )
    assert first.status_code == 200, first.text
    first_data = first.json()
    assert len(first_data["applied"]) == 1
    assert first_data["applied"][0]["status"] == "applied"
    assert first_data["applied"][0]["record"]["version"] == 1
    rev1 = first_data["latest_revision"]

    # Retry identical mutation_id -> idempotent_replay, no version or revision bump
    replay = await client.post(
        "/api/v1/memory/sync",
        headers={"Authorization": f"Bearer {tok}"},
        json=sync_payload,
    )
    assert replay.status_code == 200
    replay_data = replay.json()
    assert replay_data["applied"][0]["status"] == "idempotent_replay"
    assert replay_data["applied"][0]["record"]["version"] == 1
    assert replay_data["applied"][0]["record"]["sync_revision"] == rev1


@pytest.mark.asyncio
async def test_sync_conflict_resolution_and_deletion_propagation(client: httpx.AsyncClient):
    user = await register_user(client, "sync_del@example.com")
    tok = user["access_token"]
    robot = await pair_test_robot(client, tok, "esp32-sync-2")
    robot_id = robot["robot_id"]

    # Device 1 creates two memories
    s1 = await client.post(
        "/api/v1/memory/sync",
        headers={"Authorization": f"Bearer {tok}"},
        json={
            "mutations": [
                {
                    "mutation_id": "m-1",
                    "memory_id": "mem-keep",
                    "robot_id": robot_id,
                    "category": "LONG_TERM",
                    "content": "Remember birthday",
                    "version": 1,
                },
                {
                    "mutation_id": "m-2",
                    "memory_id": "mem-remove",
                    "robot_id": robot_id,
                    "category": "SHORT_TERM",
                    "content": "Temporary turn",
                    "version": 1,
                },
            ]
        },
    )
    assert s1.status_code == 200

    # Device 2 performs initial delta pull
    pull1 = await client.get(
        "/api/v1/memory/changes?since_revision=0",
        headers={"Authorization": f"Bearer {tok}"},
    )
    assert pull1.status_code == 200
    p1_data = pull1.json()
    assert len(p1_data["changes"]) == 2
    cursor1 = p1_data["next_revision"]

    # Update mem-keep to version 2
    upd = await client.put(
        "/api/v1/memory/mem-keep",
        headers={"Authorization": f"Bearer {tok}"},
        json={"content": "Remember birthday in May", "expected_version": 1},
    )
    assert upd.status_code == 200
    assert upd.json()["version"] == 2

    # Stale client mutation with version=1 triggers conflict with authoritative server record
    stale = await client.post(
        "/api/v1/memory/sync",
        headers={"Authorization": f"Bearer {tok}"},
        json={
            "mutations": [
                {
                    "mutation_id": "m-stale-1",
                    "memory_id": "mem-keep",
                    "robot_id": robot_id,
                    "category": "LONG_TERM",
                    "content": "Stale overwrite",
                    "version": 1,
                    "updated_at": "2020-01-01T00:00:00Z",
                }
            ]
        },
    )
    assert stale.status_code == 200
    assert len(stale.json()["conflicts"]) == 1
    assert stale.json()["conflicts"][0]["record"]["content"] == "Remember birthday in May"

    # Device 1 deletes mem-remove
    del_resp = await client.delete(
        "/api/v1/memory/mem-remove",
        headers={"Authorization": f"Bearer {tok}"},
    )
    assert del_resp.status_code == 200
    assert del_resp.json()["deleted_at"] is not None

    # Active listing excludes deleted memory
    active = await client.get("/api/v1/memory", headers={"Authorization": f"Bearer {tok}"})
    assert [m["memory_id"] for m in active.json()] == ["mem-keep"]

    # Device 2 polls /changes from cursor1 and receives update + deletion tombstone
    pull2 = await client.get(
        f"/api/v1/memory/changes?since_revision={cursor1}",
        headers={"Authorization": f"Bearer {tok}"},
    )
    assert pull2.status_code == 200
    changes_by_id = {c["memory_id"]: c for c in pull2.json()["changes"]}
    assert "mem-keep" in changes_by_id
    assert changes_by_id["mem-remove"]["deleted_at"] is not None
    assert changes_by_id["mem-remove"]["content"] == ""
