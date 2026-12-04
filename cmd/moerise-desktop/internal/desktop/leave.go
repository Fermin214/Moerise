package desktop

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"sync"
)

type LeaveCheck struct {
	mu     sync.Mutex
	id     string
	origin string
	reply  chan bool
}

func (check *LeaveCheck) NeedsConfirmation(ctx context.Context, origin string, send func(string)) bool {
	var nonce [16]byte
	_, _ = rand.Read(nonce[:])
	id := hex.EncodeToString(nonce[:])
	reply := make(chan bool, 1)
	check.mu.Lock()
	if check.reply != nil {
		check.mu.Unlock()
		return false
	}
	check.id, check.origin, check.reply = id, origin, reply
	check.mu.Unlock()
	defer func() {
		check.mu.Lock()
		check.id, check.origin, check.reply = "", "", nil
		check.mu.Unlock()
	}()
	send(id)
	select {
	case dirty := <-reply:
		return dirty
	case <-ctx.Done():
		select {
		case dirty := <-reply:
			return dirty
		default:
			return false
		}
	}
}

func (check *LeaveCheck) Receive(id, origin string, dirty bool) bool {
	check.mu.Lock()
	defer check.mu.Unlock()
	if id == "" || id != check.id || origin != check.origin {
		return false
	}
	check.id = ""
	check.reply <- dirty
	return true
}
