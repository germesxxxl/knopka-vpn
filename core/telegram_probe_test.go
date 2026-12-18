package core

import (
	"bytes"
	"encoding/binary"
	"testing"
	"time"
)

func TestTelegramRequestFrame(t *testing.T) {
	nonce := [telegramNonceSize]byte{5, 6, 9}
	now := time.Unix(1_750_000_000, 250_000_000)
	request := telegramRequest(nonce, now)
	if len(request) != 42 || request[0] != 0xef || request[1] != 10 {
		t.Fatalf("unexpected abridged frame: %x", request)
	}
	message := request[2:]
	messageID := binary.LittleEndian.Uint64(message[8:16])
	if binary.LittleEndian.Uint64(message[:8]) != 0 ||
		messageID>>32 != uint64(now.Unix()) || messageID&0xffffffff != 0x40000000 ||
		binary.LittleEndian.Uint32(message[16:20]) != 20 ||
		binary.LittleEndian.Uint32(message[20:24]) != telegramReqPQMulti ||
		!bytes.Equal(message[24:], nonce[:]) {
		t.Fatalf("unexpected unencrypted request: %x", message)
	}
}

func TestTelegramRequiresValidMatchingReply(t *testing.T) {
	nonce := [telegramNonceSize]byte{3, 5, 7}
	response := make([]byte, 1+telegramMessageHeader+64)
	response[0] = byte((len(response) - 1) / 4)
	message := response[1:]
	binary.LittleEndian.PutUint64(message[8:16], 1)
	binary.LittleEndian.PutUint32(message[16:20], 64)
	body := message[telegramMessageHeader:]
	binary.LittleEndian.PutUint32(body[:4], telegramResPQ)
	copy(body[4:], nonce[:])
	body[36] = 8
	binary.LittleEndian.PutUint32(body[48:52], telegramTLVector)
	binary.LittleEndian.PutUint32(body[52:56], 1)
	binary.LittleEndian.PutUint64(body[56:64], 123)

	if !telegramReplyMatches(bytes.NewReader(response), nonce) {
		t.Fatal("valid matching resPQ was rejected")
	}
	wrongNonce := nonce
	wrongNonce[15] = 50
	if telegramReplyMatches(bytes.NewReader(response), wrongNonce) {
		t.Error("old resPQ with a different nonce was accepted")
	}
	for _, invalid := range [][]byte{
		nil,
		{0xef},
		{0x7f, 0xff, 0xff, 0xff},
		response[:len(response)-1],
	} {
		if telegramReplyMatches(bytes.NewReader(invalid), nonce) {
			t.Errorf("incomplete or invalid frame was accepted: %x", invalid)
		}
	}
	body[52] = 2
	if telegramReplyMatches(bytes.NewReader(response), nonce) {
		t.Error("response claiming an extra fingerprint was accepted")
	}
}
