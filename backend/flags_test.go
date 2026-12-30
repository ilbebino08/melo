/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */

package main

import (
	"encoding/json"
	"net/http"
	"testing"

	"github.com/aarush-io/melo/backend/protocol"
)

// allFlags has every bit set, so all the unassigned ones too.
const allFlags = float64(4294967295)

func memberFlags(t *testing.T, members interface{}, memberId interface{}) interface{} {
	t.Helper()
	for _, raw := range members.([]interface{}) {
		if m := raw.(map[string]interface{}); m["memberId"] == memberId {
			return m["flags"]
		}
	}
	t.Fatalf("member %v missing from %v", memberId, members)
	return nil
}

func TestAnAppThatKnowsNoFlagsGetsZeros(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	host, guest, _, guestWS := hostAndGuest(t, ts)
	if guest.You["flags"] != 0.0 || host.Party["flags"] != 0.0 {
		t.Fatalf("flags must start at zero, got %v and %v", guest.You["flags"], host.Party["flags"])
	}
	if guest.Party["protocol"] != float64(protocol.Version) || guest.Party["serverFlags"] != float64(protocol.ServerFlags) {
		t.Fatalf("the server must say what it can do, got %v", guest.Party)
	}
	// A frame from a later app is passed over in silence.
	_ = guestWS.WriteJSON(map[string]interface{}{"type": "fromTheFuture", "flags": 1})
	if frames := framesUntilPong(t, guestWS); len(frames) != 0 {
		t.Fatalf("an unknown frame must be ignored, got %v", frames)
	}
}

func TestUnknownFlagsPassThrough(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	host := createRoom(t, ts, `{"userId":"h","deviceId":"h","displayName":"Host","flags":4294967295,"roomFlags":2147483648}`)
	t.Cleanup(func() { store.Drop(host.Code) })
	guest := joinRoom(t, ts, host.Code, "g")
	if memberFlags(t, guest.Party["members"], host.You["memberId"]) != allFlags || guest.Party["flags"] != 2147483648.0 {
		t.Fatalf("flags sent on create were changed: %v", guest.Party)
	}
	hostWS, guestWS := dialRoom(t, ts, host.Code, host.Token), dialRoom(t, ts, host.Code, guest.Token)
	defer hostWS.Close()
	defer guestWS.Close()
	framesUntilPong(t, guestWS)
	framesUntilPong(t, hostWS)

	_ = guestWS.WriteJSON(map[string]interface{}{"type": "flags", "flags": 4294967295})
	frames := framesUntilPong(t, guestWS)
	if len(frames) != 1 || frames[0]["type"] != protocol.FrameMembers || memberFlags(t, frames[0]["members"], guest.You["memberId"]) != allFlags {
		t.Fatalf("expected one members frame with the guest's flags, got %v", frames)
	}
	framesUntilPong(t, hostWS)
	_ = hostWS.WriteJSON(map[string]interface{}{"type": "roomFlags", "flags": 4294967295})
	frames = framesUntilPong(t, hostWS)
	if len(frames) != 1 || frames[0]["type"] != protocol.FrameMembers || frames[0]["flags"] != allFlags {
		t.Fatalf("expected one members frame with the room's flags, got %v", frames)
	}
}

func TestOnlyTheHostSetsRoomFlags(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	_, _, hostWS, guestWS := hostAndGuest(t, ts)
	_ = guestWS.WriteJSON(map[string]interface{}{"type": "roomFlags", "flags": 1})
	frames := framesUntilPong(t, guestWS)
	if len(frames) != 1 || frames[0]["error"] != "host_only" {
		t.Fatalf("expected host_only, got %v", frames)
	}
	if frames := framesUntilPong(t, hostWS); len(frames) != 0 {
		t.Fatalf("a refused change must not be told, got %v", frames)
	}
}

func TestUnusableFlagsAreIgnored(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	_, _, hostWS, _ := hostAndGuest(t, ts)
	// The last one is valid but unchanged.
	for _, bad := range []interface{}{nil, -1, 1.5, 4294967296, "1", true, 0} {
		_ = hostWS.WriteJSON(map[string]interface{}{"type": "flags", "flags": bad})
		_ = hostWS.WriteJSON(map[string]interface{}{"type": "roomFlags", "flags": bad})
		if frames := framesUntilPong(t, hostWS); len(frames) != 0 {
			t.Fatalf("flags %v must be ignored, got %v", bad, frames)
		}
	}
	// Nor do they keep anyone out.
	for _, bad := range []string{`"x"`, `-1`, `1.5`, `4294967296`, `null`, `{}`} {
		var req protocol.JoinRequest
		if err := json.Unmarshal([]byte(`{"flags":`+bad+`,"roomFlags":`+bad+`}`), &req); err != nil || req.Flags != 0 || req.RoomFlags != 0 {
			t.Fatalf("flags %s must read as zero, got %v %v", bad, req, err)
		}
	}
	room := createRoom(t, ts, `{"userId":"b","deviceId":"b","displayName":"B","flags":"x","roomFlags":-1}`)
	t.Cleanup(func() { store.Drop(room.Code) })
}

// The join body comes from the app now running, which may be older or newer
// than the one that joined first.
func TestRejoinTakesTheFlagsOfTheAppNowRunning(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	host := createRoom(t, ts, `{"userId":"h","deviceId":"h","displayName":"Host","flags":5,"roomFlags":8}`)
	t.Cleanup(func() { store.Drop(host.Code) })
	for body, want := range map[string]float64{`,"flags":6`: 6, ``: 0} {
		res, raw := postJSON(t, ts.URL+"/api/parties/"+host.Code+"/join", `{"userId":"h","deviceId":"h","displayName":"Host"`+body+`}`, host.Token)
		var again roomMembership
		if err := json.Unmarshal(raw, &again); err != nil || res.StatusCode != http.StatusOK {
			t.Fatalf("rejoin: %d %s", res.StatusCode, raw)
		}
		if again.You["flags"] != want || again.Party["flags"] != 8.0 {
			t.Fatalf("expected member flags %v and the room's kept, got %v", want, again)
		}
	}
}
