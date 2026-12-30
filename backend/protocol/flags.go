/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */

package protocol

import (
	"encoding/json"
	"math"
)

// Version is the wire protocol's generation. It only goes up for a change that
// an older app cannot simply ignore; anything else gets a flag instead.
const Version = 1

// Flags is a field of 32 bits set aside for later, as the reserved bits of an
// IPv4 header are. Zero means "nothing special", an unassigned bit is sent as
// zero, and a reader ignores the bits it does not know. The server passes the
// members' and the room's flags on untouched, so apps can take a bit into use
// without a new server.
type Flags uint32

// What this server can do, one bit each. A bit is never given a second meaning,
// even once its feature is gone.
const (
	// ServerListening: the listening frame is understood.
	ServerListening Flags = 1 << 0
	// ServerUpcomingEdits: queueRemove and queueMove take a copy still to come
	// before one already played.
	ServerUpcomingEdits Flags = 1 << 1

	// Bits 2 to 31 are reserved.
)

// ServerFlags is what this build announces.
const ServerFlags = ServerListening | ServerUpcomingEdits

// ParseFlags reads flags from decoded JSON. False for anything but a whole
// number that fits 32 bits.
func ParseFlags(raw interface{}) (Flags, bool) {
	n, ok := raw.(float64)
	if !ok || n < 0 || n > math.MaxUint32 || n != math.Trunc(n) {
		return 0, false
	}
	return Flags(n), true
}

// UnmarshalJSON reads anything unusable as zero: a flag this server cannot read
// must never keep a device out of a room.
func (f *Flags) UnmarshalJSON(data []byte) error {
	var raw interface{}
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	*f, _ = ParseFlags(raw)
	return nil
}
