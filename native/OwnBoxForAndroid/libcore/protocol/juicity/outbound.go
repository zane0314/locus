package juicity

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"net"
	"os"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	// dyhkwong/sing-juicity 已停更且与 quic-go v0.59 不兼容，
	// 换用活跃维护的 exclavenetwork fork（与官方 sing-box v1.13.15 依赖树一致，husi 同款）。
	"github.com/exclavenetwork/sing-juicity"
	"github.com/gofrs/uuid/v5"
)

const TypeJuicity = "juicity"

type JuicityOutboundOptions struct {
	option.DialerOptions
	option.ServerOptions
	UUID     string `json:"uuid,omitempty"`
	Password string `json:"password,omitempty"`
	option.OutboundTLSOptionsContainer
	PinCertSha256 string `json:"pin_cert_sha256,omitempty"`
}

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[JuicityOutboundOptions](registry, TypeJuicity, NewOutbound)
}

type juicityClient interface {
	DialConn(ctx context.Context, destination M.Socksaddr) (net.Conn, error)
	ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error)
	CloseWithError(err error) error
}

var (
	_ adapter.Outbound                = (*Outbound)(nil)
	_ adapter.Lifecycle               = (*Outbound)(nil)
	_ adapter.InterfaceUpdateListener = (*Outbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*Outbound)(nil)
)

type Outbound struct {
	outbound.Adapter
	logger      logger.ContextLogger
	client      juicityClient
	idleAccess  sync.Mutex
	activeConns int32
	keepIdle    bool
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options JuicityOutboundOptions) (adapter.Outbound, error) {
	if options.TLS == nil || !options.TLS.Enabled {
		return nil, C.ErrTLSRequired
	}
	outboundDialer, err := dialer.NewWithOptions(dialer.Options{
		Context:        ctx,
		Options:        options.DialerOptions,
		RemoteIsDomain: options.ServerIsDomain(),
	})
	if err != nil {
		return nil, err
	}
	if options.TLS.ALPN == nil { // not len(options.TLS.ALPN) > 0
		options.TLS.ALPN = []string{"h3"}
	}
	// 官方 v1.13 签名：NewSTDClient(ctx, logger, serverAddress, options)
	tlsConfig, err := tls.NewSTDClient(ctx, logger, options.Server, *options.TLS)
	if err != nil {
		return nil, err
	}
	if options.PinCertSha256 != "" {
		pinCertSha256, err := tryDecodeBase64(options.PinCertSha256)
		if err != nil {
			return nil, E.Cause(err, "decode pin cert sha256")
		}
		stdTLSConfig, _ := tlsConfig.STDConfig()
		stdTLSConfig.VerifyPeerCertificate = func(rawCerts [][]byte, verifiedChains [][]*x509.Certificate) error {
			peerHash := certChainHash(rawCerts)
			if !bytes.Equal(pinCertSha256, peerHash) {
				return E.New("peer cert hash mismatch")
			}
			return nil
		}
		stdTLSConfig.InsecureSkipVerify = true
	}
	uuidInstance, err := uuid.FromString(options.UUID)
	if err != nil {
		return nil, err
	}
	client, err := juicity.NewClient(juicity.ClientOptions{
		Context:       ctx,
		Dialer:        outboundDialer,
		ServerAddress: options.Build(),
		TLSConfig:     tlsConfig,
		UUID:          [uuid.Size]byte(uuidInstance.Bytes()),
		Password:      options.Password,
	})
	if err != nil {
		return nil, err
	}
	out := &Outbound{
		Adapter:  outbound.NewAdapterWithDialerOptions(TypeJuicity, tag, []string{N.NetworkTCP, N.NetworkUDP}, options.DialerOptions),
		logger:   logger,
		client:   client,
		keepIdle: true,
	}
	return out, nil
}

func (o *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateInitialize {
		return nil
	}
	scope.Add(o.Close)
	return nil
}

func (o *Outbound) InterfaceUpdated(ctx context.Context) {
	if o.client != nil {
		_ = o.client.CloseWithError(E.New("network changed"))
	}
}

func (o *Outbound) SetKeepIdleConnections(keep bool) {
	o.idleAccess.Lock()
	defer o.idleAccess.Unlock()
	o.keepIdle = keep
	if !keep && o.client != nil && o.activeConns <= 0 {
		_ = o.client.CloseWithError(E.New("idle connection closed"))
	}
}

func (o *Outbound) CloseIdleConnections() {
	o.idleAccess.Lock()
	defer o.idleAccess.Unlock()
	if o.client != nil && o.activeConns <= 0 {
		_ = o.client.CloseWithError(E.New("idle connection closed"))
	}
}

func (o *Outbound) acquireDialSlot() {
	o.idleAccess.Lock()
	o.activeConns++
	o.idleAccess.Unlock()
}

func (o *Outbound) releaseDialSlot() {
	o.idleAccess.Lock()
	defer o.idleAccess.Unlock()
	o.activeConns--
	if o.activeConns <= 0 && !o.keepIdle && o.client != nil {
		_ = o.client.CloseWithError(E.New("idle connection closed"))
	}
}

func (o *Outbound) Close() error {
	if o.client == nil {
		return nil
	}
	return o.client.CloseWithError(os.ErrClosed)
}

type trackedJuicityConn struct {
	net.Conn
	onClose func()
	once    sync.Once
}

func (c *trackedJuicityConn) Close() error {
	err := c.Conn.Close()
	c.once.Do(c.onClose)
	return err
}

type trackedJuicityPacketConn struct {
	net.PacketConn
	onClose func()
	once    sync.Once
}

func (c *trackedJuicityPacketConn) Close() error {
	err := c.PacketConn.Close()
	c.once.Do(c.onClose)
	return err
}

func (o *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	switch network {
	case N.NetworkTCP:
		ctx, metadata := adapter.ExtendContext(ctx)
		metadata.Outbound = o.Tag()
		metadata.Destination = destination
		o.logger.InfoContext(ctx, "outbound connection to ", destination)
		o.acquireDialSlot()
		conn, err := o.client.DialConn(ctx, destination)
		if err != nil {
			o.releaseDialSlot()
			return nil, err
		}
		return &trackedJuicityConn{Conn: conn, onClose: o.releaseDialSlot}, nil
	case N.NetworkUDP:
		conn, err := o.ListenPacket(ctx, destination)
		if err != nil {
			return nil, err
		}
		return bufio.NewBindPacketConn(conn, destination), nil
	default:
		return nil, E.New("unsupported network: ", network)
	}
}

func (o *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	o.logger.InfoContext(ctx, "outbound packet connection to ", destination)
	o.acquireDialSlot()
	conn, err := o.client.ListenPacket(ctx, destination)
	if err != nil {
		o.releaseDialSlot()
		return nil, err
	}
	return &trackedJuicityPacketConn{PacketConn: conn, onClose: o.releaseDialSlot}, nil
}

// https://github.com/juicity/juicity/blob/412dbe43e091788c5464eb2d6e9c169bdf39f19c/cmd/client/run.go#L86-L96
func tryDecodeBase64(raw string) ([]byte, error) {
	var errors []error
	decoders := []*base64.Encoding{base64.URLEncoding, base64.StdEncoding}
	for _, decoder := range decoders {
		decoded, err := decoder.DecodeString(raw)
		if err == nil {
			return decoded, nil
		}
		errors = append(errors, err)
	}
	decoded, err := hex.DecodeString(raw)
	if err == nil {
		return decoded, nil
	}
	errors = append(errors, err)
	return nil, E.Cause(E.Errors(errors...), "try decoding base64")
}

func certChainHash(rawCerts [][]byte) []byte {
	var chainHash []byte
	for _, cert := range rawCerts {
		certHash := sha256.Sum256(cert)
		if chainHash == nil {
			chainHash = certHash[:]
		} else {
			newHash := sha256.Sum256(append(chainHash, certHash[:]...))
			chainHash = newHash[:]
		}
	}
	return chainHash
}
