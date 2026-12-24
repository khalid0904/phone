// Package wabridge links the app to WhatsApp as a companion device and sends messages.
// Incoming messages are dropped here, unread, except direct ones from the numbers given to SetReaders.
// Chat history is never fetched, and nothing incoming is stored.
package wabridge

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"os"
	"strings"
	"sync"
	"time"

	_ "github.com/mattn/go-sqlite3"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
	"google.golang.org/protobuf/proto"
)

// Listener is told about QR codes and the connection. States: unlinked, connecting, connected,
// disconnected, banned, outdated, error.
type Listener interface {
	OnQR(code string)
	OnState(state string, detail string)
	// OnMessage gets a direct message from one of the readers. An empty text means a voice message.
	OnMessage(id string, phone string, text string, at int64)
	// OnSkip tells why a direct message was not passed on: stranger, unknown, unreadable. Nothing else about it.
	OnSkip(reason string)
}

type Bridge struct {
	mu        sync.Mutex
	container *sqlstore.Container
	client    *whatsmeow.Client
	listener  Listener
	stopPair  context.CancelFunc
	qrReady   chan struct{}
	readMu    sync.Mutex
	readers   map[string]bool
}

// Open loads the saved session, if any. It does not connect.
func Open(path string, l Listener) (*Bridge, error) {
	store.SetOSInfo("Call Watch", [3]uint32{1, 0, 0})
	c, err := sqlstore.New(context.Background(), "sqlite3", "file:"+path+"?_foreign_keys=on&_busy_timeout=5000", waLog.Noop)
	if err != nil {
		return nil, err
	}
	b := &Bridge{container: c, listener: l}
	if err = b.reset(); err != nil {
		return nil, err
	}
	return b, nil
}

func (b *Bridge) reset() error {
	device, err := b.container.GetFirstDevice(context.Background())
	if err != nil {
		return err
	}
	if b.client != nil {
		b.client.Disconnect()
	}
	b.client = whatsmeow.NewClient(device, waLog.Noop)
	b.client.ManualHistorySyncDownload = true
	b.client.DisableManualHistorySyncReceipt = true
	client := b.client
	client.AddEventHandler(func(e any) { b.handle(client, e) })
	return nil
}

// SetReaders sets whose messages are passed on: international numbers separated by commas, or nothing.
func (b *Bridge) SetReaders(phones string) {
	readers := map[string]bool{}
	for _, p := range strings.Split(phones, ",") {
		if p != "" {
			readers[p] = true
		}
	}
	b.readMu.Lock()
	b.readers = readers
	b.readMu.Unlock()
}

func (b *Bridge) incoming(client *whatsmeow.Client, evt *events.Message) {
	b.readMu.Lock()
	readers := b.readers
	b.readMu.Unlock()
	info := evt.Info
	if len(readers) == 0 || info.IsGroup || info.Chat.IsBroadcastList() || evt.IsEdit || evt.SourceWebMsg != nil || client.Store.ID == nil {
		return
	}
	var phone string
	if info.IsFromMe {
		// Only the owner's chat with himself, when his own number is the linked one
		if info.Chat.User != client.Store.ID.User && info.Chat.User != client.Store.GetLID().User {
			return
		}
		phone = client.Store.ID.User
	} else {
		sender := info.Sender
		if sender.Server == types.HiddenUserServer {
			sender = info.SenderAlt
			if sender.IsEmpty() {
				sender, _ = client.Store.LIDs.GetPNForLID(context.Background(), info.Sender.ToNonAD())
			}
		}
		if sender.Server == types.DefaultUserServer {
			phone = sender.User
		} else if info.Sender.Server == types.HiddenUserServer {
			// The number is hidden: compare with the hidden address of each reader instead
			for r := range readers {
				lid, _ := client.Store.LIDs.GetLIDForPN(context.Background(), types.NewJID(r, types.DefaultUserServer))
				if lid.User != "" && lid.User == info.Sender.User {
					phone = r
				}
			}
			if phone == "" {
				b.listener.OnSkip("unknown")
				return
			}
		} else {
			return
		}
	}
	if !readers[phone] {
		b.listener.OnSkip("stranger")
		return
	}
	text := evt.Message.GetConversation()
	if text == "" {
		text = evt.Message.GetExtendedTextMessage().GetText()
	}
	if text == "" && evt.Message.GetAudioMessage() == nil {
		return
	}
	b.listener.OnMessage(string(info.ID), phone, text, info.Timestamp.Unix())
}

func (b *Bridge) handle(client *whatsmeow.Client, e any) {
	switch evt := e.(type) {
	case *events.Message:
		b.incoming(client, evt)
	case *events.UndecryptableMessage:
		b.readMu.Lock()
		on := len(b.readers) > 0
		b.readMu.Unlock()
		if on && !evt.Info.IsGroup && !evt.Info.Chat.IsBroadcastList() {
			b.listener.OnSkip("unreadable")
		}
	case *events.Connected:
		b.listener.OnState("connected", "")
	case *events.Disconnected:
		b.listener.OnState("disconnected", "")
	case *events.LoggedOut:
		go func() {
			b.mu.Lock()
			err := b.reset()
			b.mu.Unlock()
			detail := evt.Reason.String()
			if err != nil {
				detail = err.Error()
			}
			b.listener.OnState("unlinked", detail)
		}()
	case *events.TemporaryBan:
		b.listener.OnState("banned", evt.String())
	case *events.ClientOutdated:
		b.listener.OnState("outdated", "")
	case *events.StreamReplaced:
		b.listener.OnState("disconnected", "stream replaced")
	}
}

// IsLinked tells whether there is a saved session.
func (b *Bridge) IsLinked() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.client.Store.ID != nil
}

func (b *Bridge) IsReady() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.client.IsConnected() && b.client.IsLoggedIn()
}

// Connect resumes the saved session. The library reconnects by itself after that.
func (b *Bridge) Connect() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.client.Store.ID == nil || b.client.IsConnected() {
		return nil
	}
	b.listener.OnState("connecting", "")
	err := b.client.Connect()
	if errors.Is(err, whatsmeow.ErrAlreadyConnected) {
		return nil
	}
	return err
}

// StartPairing connects a new device; QR codes arrive through the listener.
func (b *Bridge) StartPairing() error {
	b.CancelPairing()
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.client.Store.ID != nil {
		return errors.New("already linked")
	}
	b.client.Disconnect()
	ctx, cancel := context.WithCancel(context.Background())
	items, err := b.client.GetQRChannel(ctx)
	if err != nil {
		cancel()
		return err
	}
	ready := make(chan struct{})
	b.stopPair, b.qrReady = cancel, ready
	b.listener.OnState("connecting", "")
	if err = b.client.Connect(); err != nil {
		cancel()
		return err
	}
	go func() {
		first := true
		for item := range items {
			switch item.Event {
			case whatsmeow.QRChannelEventCode:
				if first {
					first = false
					close(ready)
				}
				b.listener.OnQR(item.Code)
			case "success":
				b.listener.OnQR("")
			default:
				b.listener.OnQR("")
				detail := item.Event
				if item.Error != nil {
					detail = item.Error.Error()
				}
				b.listener.OnState("unlinked", detail)
			}
		}
	}()
	return nil
}

// PairCode returns the code to type on the phone, as an alternative to the QR. Call after StartPairing.
func (b *Bridge) PairCode(phone string) (string, error) {
	b.mu.Lock()
	client, ready := b.client, b.qrReady
	b.mu.Unlock()
	if ready == nil {
		return "", errors.New("pairing not started")
	}
	select {
	case <-ready:
	case <-time.After(20 * time.Second):
		return "", errors.New("no answer from WhatsApp")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	return client.PairPhone(ctx, phone, true, whatsmeow.PairClientChrome, "Chrome (Linux)")
}

func (b *Bridge) CancelPairing() {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.stopPair != nil {
		b.stopPair()
		b.stopPair, b.qrReady = nil, nil
	}
}

// Unlink removes this device from the WhatsApp account and deletes the session.
func (b *Bridge) Unlink() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	var err error
	if b.client.Store.ID != nil {
		if err = b.client.Logout(ctx); err != nil {
			b.client.Disconnect()
			err = b.client.Store.Delete(context.Background())
		}
	}
	if e := b.reset(); e != nil {
		return e
	}
	b.listener.OnState("unlinked", "")
	return err
}

func (b *Bridge) Close() {
	b.CancelPairing()
	b.mu.Lock()
	defer b.mu.Unlock()
	b.client.Disconnect()
}

// Exists tells whether an international number has WhatsApp.
func (b *Bridge) Exists(phone string) (bool, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	r, err := b.current().IsOnWhatsApp(ctx, []string{"+" + phone})
	if err != nil {
		return false, err
	}
	return len(r) > 0 && r[0].IsIn, nil
}

func (b *Bridge) current() *whatsmeow.Client {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.client
}

// SendText sends one message. The same key always gives the same message ID, so a repeat after a
// lost reply does not show up twice.
func (b *Bridge) SendText(phone, key, text string) error {
	return b.send(phone, key, &waE2E.Message{Conversation: proto.String(text)})
}

// SendPDF sends a document with a caption.
func (b *Bridge) SendPDF(phone, key, path, name, caption string) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	up, err := b.current().Upload(ctx, data, whatsmeow.MediaDocument)
	if err != nil {
		return err
	}
	return b.send(phone, key, &waE2E.Message{DocumentMessage: &waE2E.DocumentMessage{
		URL:           proto.String(up.URL),
		DirectPath:    proto.String(up.DirectPath),
		MediaKey:      up.MediaKey,
		FileEncSHA256: up.FileEncSHA256,
		FileSHA256:    up.FileSHA256,
		FileLength:    proto.Uint64(up.FileLength),
		Mimetype:      proto.String("application/pdf"),
		FileName:      proto.String(name),
		Title:         proto.String(name),
		Caption:       proto.String(caption),
	}})
}

func (b *Bridge) send(phone, key string, m *waE2E.Message) error {
	client := b.current()
	if !client.IsLoggedIn() {
		return errors.New("not connected")
	}
	sum := sha256.Sum256([]byte(key + "|" + phone))
	id := "3EB0" + strings.ToUpper(fmt.Sprintf("%x", sum[:9]))
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	_, err := client.SendMessage(ctx, types.NewJID(phone, types.DefaultUserServer), m, whatsmeow.SendRequestExtra{ID: id})
	return err
}
