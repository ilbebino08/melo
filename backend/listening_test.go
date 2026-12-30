package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gorilla/websocket"

	"github.com/aarush-io/melo/backend/protocol"
)

// framesUntilPong pings and returns every frame that came before the answer,
// which is everything the server had to say to this socket until now.
func framesUntilPong(t *testing.T, ws *websocket.Conn) []map[string]interface{} {
	t.Helper()
	if err := ws.WriteJSON(map[string]interface{}{"type": "ping", "clientMs": 1}); err != nil {
		t.Fatalf("ping: %v", err)
	}
	var frames []map[string]interface{}
	for {
		var frame map[string]interface{}
		if err := ws.ReadJSON(&frame); err != nil {
			t.Fatalf("waiting for pong: %v", err)
		}
		if frame["type"] == protocol.FramePong {
			return frames
		}
		frames = append(frames, frame)
	}
}

// listeningOf reads one member's flag from a list of members on the wire.
func listeningOf(t *testing.T, members interface{}, memberId interface{}) interface{} {
	t.Helper()
	for _, raw := range members.([]interface{}) {
		m := raw.(map[string]interface{})
		if m["memberId"] == memberId {
			return m["listening"]
		}
	}
	t.Fatalf("member %v missing from %v", memberId, members)
	return nil
}

// hostAndGuest opens a room with both sockets connected and nothing left to read.
func hostAndGuest(t *testing.T, ts *httptest.Server) (host, guest roomMembership, hostWS, guestWS *websocket.Conn) {
	t.Helper()
	host = createRoom(t, ts, `{"userId":"h","deviceId":"h","displayName":"Host"}`)
	// The store outlives the test server and caps how many rooms it holds.
	t.Cleanup(func() { store.Drop(host.Code) })
	guest = joinRoom(t, ts, host.Code, "g")
	hostWS = dialRoom(t, ts, host.Code, host.Token)
	t.Cleanup(func() { hostWS.Close() })
	guestWS = dialRoom(t, ts, host.Code, guest.Token)
	t.Cleanup(func() { guestWS.Close() })
	framesUntilPong(t, guestWS)
	framesUntilPong(t, hostWS)
	return host, guest, hostWS, guestWS
}

func TestListeningIsToldToTheRoomWithoutTouchingPlayback(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	// The room is host-only, as every Melo room starts: the frame is no control.
	host, guest, hostWS, guestWS := hostAndGuest(t, ts)
	if guest.You["listening"] != true || listeningOf(t, guest.Party["members"], host.You["memberId"]) != true {
		t.Fatalf("members must listen by default, got %v", guest)
	}
	seq := guest.Party["playback"].(map[string]interface{})["seq"]

	for _, enabled := range []bool{false, true} {
		_ = guestWS.WriteJSON(map[string]interface{}{"type": "listening", "enabled": enabled})
		// The guest first, so its frame is handled before the host asks.
		for _, ws := range []*websocket.Conn{guestWS, hostWS} {
			frames := framesUntilPong(t, ws)
			if len(frames) != 1 || frames[0]["type"] != protocol.FrameMembers {
				t.Fatalf("expected one members frame alone, got %v", frames)
			}
			if got := listeningOf(t, frames[0]["members"], guest.You["memberId"]); got != enabled {
				t.Fatalf("expected the guest's listening to be %v, got %v", enabled, got)
			}
			if listeningOf(t, frames[0]["members"], host.You["memberId"]) != true {
				t.Fatal("the frame must only change its sender")
			}
		}
	}
	_ = guestWS.WriteJSON(map[string]interface{}{"type": "sync"})
	if got := readUntil(t, guestWS, protocol.FrameState)["playback"].(map[string]interface{})["seq"]; got != seq {
		t.Fatalf("listening must not bump the playback seq: %v -> %v", seq, got)
	}
}

func TestListeningIgnoresWhatChangesNothing(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	_, _, hostWS, guestWS := hostAndGuest(t, ts)

	for _, frame := range []map[string]interface{}{
		{"type": "listening", "enabled": true},
		{"type": "listening"},
		{"type": "listening", "enabled": "false"},
		{"type": "listening", "enabled": 0},
		{"type": "listening", "enabled": nil},
	} {
		_ = guestWS.WriteJSON(frame)
		if got := framesUntilPong(t, guestWS); len(got) != 0 {
			t.Fatalf("%v must be answered with nothing, got %v", frame, got)
		}
	}
	if got := framesUntilPong(t, hostWS); len(got) != 0 {
		t.Fatalf("the room must hear nothing, got %v", got)
	}
}

func TestListeningSurvivesReconnectAndRejoin(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	host, guest, _, guestWS := hostAndGuest(t, ts)
	_ = guestWS.WriteJSON(map[string]interface{}{"type": "listening", "enabled": false})
	framesUntilPong(t, guestWS)
	guestWS.Close()

	again := dialRoom(t, ts, host.Code, guest.Token)
	defer again.Close()
	welcome := readUntil(t, again, protocol.FrameWelcome)
	if welcome["you"].(map[string]interface{})["listening"] != false ||
		listeningOf(t, welcome["party"].(map[string]interface{})["members"], guest.You["memberId"]) != false {
		t.Fatalf("a reconnect must keep listening off, got %v", welcome)
	}

	res, raw := postJSON(t, ts.URL+"/api/parties/"+host.Code+"/join",
		`{"userId":"g","deviceId":"g","displayName":"g"}`, guest.Token)
	if res.StatusCode != http.StatusOK || !strings.Contains(string(raw), `"listening":false`) {
		t.Fatalf("a rejoin must keep listening off, got %d %s", res.StatusCode, raw)
	}
}

func TestListeningSpendsTheFrameBudget(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	_, _, _, guestWS := hostAndGuest(t, ts)
	for i := 0; i < 200; i++ {
		_ = guestWS.WriteJSON(map[string]interface{}{"type": "listening", "enabled": true})
	}
	if frame := readUntil(t, guestWS, protocol.FrameError); frame["error"] != "rate_limited" {
		t.Fatalf("expected rate_limited, got %v", frame)
	}
}

func wireTracks(ids ...string) []interface{} {
	tracks := make([]interface{}, 0, len(ids))
	for _, id := range ids {
		tracks = append(tracks, map[string]interface{}{"videoId": id, "title": id})
	}
	return tracks
}

func queueIds(party map[string]interface{}) string {
	ids := []string{}
	for _, raw := range party["queue"].(map[string]interface{})["items"].([]interface{}) {
		ids = append(ids, raw.(map[string]interface{})["videoId"].(string))
	}
	return strings.Join(ids, " ")
}

// guestControls are every way a listener may move the music or the queue, each
// from the queue [a b c d e] with c playing.
var guestControls = []struct {
	name    string
	control map[string]interface{}
	queue   string
	index   float64
	playing string
}{
	{"queueRemove", map[string]interface{}{"action": "queueRemove", "videoId": "d"}, "a b c e", 2, "c"},
	{"queueMove", map[string]interface{}{"action": "queueMove", "fromIndex": 3, "toIndex": 4, "videoId": "d"}, "a b c e d", 2, "c"},
	{"queueClear", map[string]interface{}{"action": "queueClear"}, "a b c", 2, "c"},
	{"setTrack outside the queue", map[string]interface{}{"action": "setTrack", "track": wireTracks("z")[0]}, "a b c d e", -1, "z"},
	{"setTrack upcoming", map[string]interface{}{"action": "setTrack", "track": wireTracks("e")[0]}, "a b c d e", 4, "e"},
	{"next", map[string]interface{}{"action": "next"}, "a b c d e", 3, "d"},
	{"previous", map[string]interface{}{"action": "previous"}, "a b c d e", 1, "b"},
}

func TestGuestControlsFollowHostOnlyControl(t *testing.T) {
	for _, hostOnly := range []bool{false, true} {
		for _, c := range guestControls {
			name := c.name + " open"
			if hostOnly {
				name = c.name + " host-only"
			}
			t.Run(name, func(t *testing.T) {
				ts := setupTestServer()
				defer ts.Close()
				host, _, hostWS, guestWS := hostAndGuest(t, ts)
				for _, setup := range []map[string]interface{}{
					{"action": "setHostOnlyControl", "enabled": hostOnly},
					{"action": "setTrack", "track": wireTracks("c")[0]},
					{"action": "setQueue", "queue": wireTracks("a", "b", "c", "d", "e"), "queueIndex": 2},
				} {
					setup["type"] = "control"
					_ = hostWS.WriteJSON(setup)
				}
				framesUntilPong(t, hostWS)
				framesUntilPong(t, guestWS)

				control := map[string]interface{}{"type": "control"}
				for key, value := range c.control {
					control[key] = value
				}
				_ = guestWS.WriteJSON(control)
				frames := framesUntilPong(t, guestWS)

				queue, index, playing := c.queue, c.index, c.playing
				if hostOnly {
					queue, index, playing = "a b c d e", 2, "c"
					if len(frames) != 1 || frames[0]["error"] != "host_only" {
						t.Fatalf("expected host_only alone, got %v", frames)
					}
				} else {
					for _, frame := range frames {
						if frame["type"] == protocol.FrameError {
							t.Fatalf("refused: %v", frame)
						}
					}
				}
				fresh := joinRoom(t, ts, host.Code, "late")
				playback := fresh.Party["playback"].(map[string]interface{})
				track := playback["track"].(map[string]interface{})["videoId"]
				if got := queueIds(fresh.Party); got != queue || playback["queueIndex"] != index || track != playing {
					t.Fatalf("expected [%s] at %v playing %s, got [%s] at %v playing %v",
						queue, index, playing, got, playback["queueIndex"], track)
				}
			})
		}
	}
}
