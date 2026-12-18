package core

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"io"
	"time"

	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
)

const (
	telegramDC              = "149.154.167.51:443" // Telegram Android's DC 2 bootstrap endpoint.
	telegramReqPQMulti      = 0xbe7e8ef1
	telegramResPQ           = 0x05162463
	telegramTLVector        = 0x1cb5c415
	telegramNonceSize       = 16
	telegramMessageHeader   = 20
	telegramMaxFrameBytes   = 1024
	telegramMaxProbeTimeout = 5000
)

// ProbeTelegram measures a Telegram exchange through one provider proxy, without
// changing the active selector. A zero result means no valid reply arrived.
func ProbeTelegram(provider, name string, timeoutMs int32) int64 {
	if timeoutMs <= 0 {
		return 0
	}
	source := tunnel.Providers()[provider]
	if source == nil {
		return 0
	}
	for _, proxy := range source.Proxies() {
		if proxy.Name() == name {
			return probeTelegram(proxy, time.Duration(min(timeoutMs, telegramMaxProbeTimeout))*time.Millisecond)
		}
	}
	return 0
}

func probeTelegram(proxy C.Proxy, timeout time.Duration) int64 {
	target := C.Metadata{NetWork: C.TCP}
	if err := target.SetRemoteAddress(telegramDC); err != nil {
		return 0
	}
	var nonce [telegramNonceSize]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return 0
	}
	started := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	conn, err := proxy.DialContext(ctx, &target)
	if err != nil {
		return 0
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()

	request := telegramRequest(nonce, started)
	if n, err := conn.Write(request); err != nil || n != len(request) {
		return 0
	}
	if !telegramReplyMatches(conn, nonce) || ctx.Err() != nil {
		return 0
	}
	return max(1, time.Since(started).Milliseconds())
}

// Serialize the first unencrypted MTProto request in an abridged frame.
// https://core.telegram.org/mtproto/auth_key
// https://core.telegram.org/mtproto/mtproto-transports
func telegramRequest(nonce [telegramNonceSize]byte, now time.Time) []byte {
	const bodySize = 4 + telegramNonceSize
	var frame [2 + telegramMessageHeader + bodySize]byte
	frame[0] = 0xef
	frame[1] = (telegramMessageHeader + bodySize) / 4
	message := frame[2:]
	fraction := (uint64(now.Nanosecond()) << 32) / uint64(time.Second)
	messageID := uint64(now.Unix())<<32 | max(4, fraction&^3)
	binary.LittleEndian.PutUint64(message[8:16], messageID)
	binary.LittleEndian.PutUint32(message[16:20], bodySize)
	binary.LittleEndian.PutUint32(message[20:24], telegramReqPQMulti)
	copy(message[24:], nonce[:])
	return frame[:]
}

func telegramReplyMatches(reader io.Reader, nonce [telegramNonceSize]byte) bool {
	var header [3]byte
	if _, err := io.ReadFull(reader, header[:1]); err != nil {
		return false
	}
	words := int(header[0])
	if words == 0x7f {
		if _, err := io.ReadFull(reader, header[:]); err != nil {
			return false
		}
		words = int(header[0]) | int(header[1])<<8 | int(header[2])<<16
		if words < 0x7f {
			return false
		}
	} else if words > 0x7f {
		return false
	}
	// A resPQ needs the constructor, two nonces, a TL bytes field and a
	// vector with at least one 64-bit key fingerprint.
	const minBody = 4 + 2*telegramNonceSize + 4 + 8 + 8
	size := words * 4
	if size < telegramMessageHeader+minBody || size > telegramMaxFrameBytes {
		return false
	}
	message := make([]byte, size)
	if _, err := io.ReadFull(reader, message); err != nil {
		return false
	}
	body := message[telegramMessageHeader:]
	if binary.LittleEndian.Uint64(message[:8]) != 0 ||
		binary.LittleEndian.Uint64(message[8:16])&3 != 1 ||
		binary.LittleEndian.Uint32(message[16:20]) != uint32(len(body)) ||
		binary.LittleEndian.Uint32(body[:4]) != telegramResPQ ||
		!bytes.Equal(body[4:4+telegramNonceSize], nonce[:]) {
		return false
	}

	pq := body[4+2*telegramNonceSize:]
	pqBytes := int(pq[0])
	if pqBytes == 0 || pqBytes > 16 {
		return false
	}
	vectorOffset := (1 + pqBytes + 3) &^ 3
	if len(pq)-vectorOffset < 16 {
		return false
	}
	vector := pq[vectorOffset:]
	return binary.LittleEndian.Uint32(vector[:4]) == telegramTLVector &&
		uint64(binary.LittleEndian.Uint32(vector[4:8]))*8 == uint64(len(vector)-8)
}
