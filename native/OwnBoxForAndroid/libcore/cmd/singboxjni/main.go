package main

/*
#include <stdlib.h>
#include "jni_bridge.h"
*/
import "C"

import (
	"encoding/json"
	"errors"
	"fmt"
	"libcore"
	"sync"
	"sync/atomic"
	"unsafe"
)

const singBoxAbiVersion = 1

var (
	handleSeq atomic.Int64

	boxMu sync.RWMutex
	boxes = map[int64]*libcore.BoxInstance{}

	speedMu sync.RWMutex
	speeds  = map[int64]*libcore.SpeedTestSession{}

	subDnsMu sync.RWMutex
	subDnss  = map[int64]*libcore.SubscriptionDNSQuery{}

	monMu    sync.RWMutex
	monitors = map[int64]libcore.InterfaceUpdateListener{}
)

func jsonOk(v any) *C.char {
	b, _ := json.Marshal(map[string]any{"ok": v})
	return C.CString(string(b))
}

func jsonErr(err error) *C.char {
	msg := "unknown error"
	if err != nil {
		msg = err.Error()
	}
	b, _ := json.Marshal(map[string]any{"err": msg})
	return C.CString(string(b))
}

func takeCErr(cErr *C.char) error {
	if cErr == nil {
		return nil
	}
	msg := C.GoString(cErr)
	C.free(unsafe.Pointer(cErr))
	return errors.New(msg)
}

func takeCString(cStr *C.char) string {
	if cStr == nil {
		return ""
	}
	s := C.GoString(cStr)
	C.free(unsafe.Pointer(cStr))
	return s
}

type jniStringIterator struct {
	items []string
	idx   int
}

func (it *jniStringIterator) HasNext() bool  { return it.idx < len(it.items) }
func (it *jniStringIterator) Next() string   { s := it.items[it.idx]; it.idx++; return s }
func (it *jniStringIterator) Length() int32  { return int32(len(it.items)) }

type jniNetIfIterator struct {
	items []*libcore.NetworkInterface
	idx   int
}

func (it *jniNetIfIterator) HasNext() bool                 { return it.idx < len(it.items) }
func (it *jniNetIfIterator) Next() *libcore.NetworkInterface { v := it.items[it.idx]; it.idx++; return v }
func (it *jniNetIfIterator) Length() int32                 { return int32(len(it.items)) }

type jniPlatformBridge struct{}

var globalBridge = &jniPlatformBridge{}

func (b *jniPlatformBridge) AutoDetectInterfaceControl(fd int32) error {
	var cErr *C.char
	rc := C.sb_cb_protect_fd(C.int(fd), &cErr)
	if err := takeCErr(cErr); err != nil {
		return err
	}
	if rc != 0 {
		return errors.New("protectFd failed")
	}
	return nil
}

func (b *jniPlatformBridge) OpenTun(singTunOptionsJson, tunPlatformOptionsJson string) (int, error) {
	c1 := C.CString(singTunOptionsJson)
	c2 := C.CString(tunPlatformOptionsJson)
	defer C.free(unsafe.Pointer(c1))
	defer C.free(unsafe.Pointer(c2))
	var cErr *C.char
	fd := C.sb_cb_open_tun(c1, c2, &cErr)
	if err := takeCErr(cErr); err != nil {
		return -1, err
	}
	if fd < 0 {
		return -1, errors.New("openTun failed")
	}
	return int(fd), nil
}

func (b *jniPlatformBridge) UseProcFS() bool {
	return C.sb_cb_use_procfs() != 0
}

func (b *jniPlatformBridge) FindConnectionOwner(ipProtocol int32, sourceAddress string, sourcePort int32, destinationAddress string, destinationPort int32) (int32, error) {
	cs := C.CString(sourceAddress)
	cd := C.CString(destinationAddress)
	defer C.free(unsafe.Pointer(cs))
	defer C.free(unsafe.Pointer(cd))
	var cErr *C.char
	uid := C.sb_cb_find_connection_owner(C.int(ipProtocol), cs, C.int(sourcePort), cd, C.int(destinationPort), &cErr)
	if err := takeCErr(cErr); err != nil {
		return -1, err
	}
	return int32(uid), nil
}

func (b *jniPlatformBridge) PackageNameByUid(uid int32) (string, error) {
	var cErr *C.char
	cRes := C.sb_cb_package_name_by_uid(C.int(uid), &cErr)
	res := takeCString(cRes)
	if err := takeCErr(cErr); err != nil {
		return "", err
	}
	return res, nil
}

func (b *jniPlatformBridge) UIDByPackageName(packageName string) (int32, error) {
	cp := C.CString(packageName)
	defer C.free(unsafe.Pointer(cp))
	var cErr *C.char
	uid := C.sb_cb_uid_by_package_name(cp, &cErr)
	if err := takeCErr(cErr); err != nil {
		return -1, err
	}
	return int32(uid), nil
}

func (b *jniPlatformBridge) WIFIState() string {
	return takeCString(C.sb_cb_wifi_state())
}

func (b *jniPlatformBridge) UseOfficialAssets() bool {
	return C.sb_cb_use_official_assets() != 0
}

func (b *jniPlatformBridge) Selector_OnProxySelected(selectorTag string, tag string) {
	cs := C.CString(selectorTag)
	ct := C.CString(tag)
	defer C.free(unsafe.Pointer(cs))
	defer C.free(unsafe.Pointer(ct))
	C.sb_cb_on_proxy_selected(cs, ct)
}

func (b *jniPlatformBridge) StartDefaultInterfaceMonitor(listener libcore.InterfaceUpdateListener) (int64, error) {
	monId := handleSeq.Add(1)
	monMu.Lock()
	monitors[monId] = listener
	monMu.Unlock()
	var cErr *C.char
	tok := C.sb_cb_start_default_interface_monitor(C.int64_t(monId), &cErr)
	if err := takeCErr(cErr); err != nil {
		monMu.Lock()
		delete(monitors, monId)
		monMu.Unlock()
		return 0, err
	}
	return int64(tok), nil
}

func (b *jniPlatformBridge) CloseDefaultInterfaceMonitor(token int64) error {
	monMu.Lock()
	delete(monitors, token)
	monMu.Unlock()
	C.sb_cb_close_default_interface_monitor(C.int64_t(token))
	return nil
}

type jsonNetInterface struct {
	Index      int32    `json:"index"`
	MTU        int32    `json:"mtu"`
	Name       string   `json:"name"`
	Flags      int32    `json:"flags"`
	Type       int32    `json:"type"`
	Metered    bool     `json:"metered"`
	Addresses  []string `json:"addresses"`
	DNSServers []string `json:"dnsServers"`
}

func (b *jniPlatformBridge) GetInterfaces() (libcore.NetworkInterfaceIterator, error) {
	var cErr *C.char
	raw := takeCString(C.sb_cb_get_interfaces_json(&cErr))
	if err := takeCErr(cErr); err != nil {
		return nil, err
	}
	var parsed []jsonNetInterface
	if err := json.Unmarshal([]byte(raw), &parsed); err != nil {
		return &jniNetIfIterator{}, nil
	}
	items := make([]*libcore.NetworkInterface, 0, len(parsed))
	for _, p := range parsed {
		items = append(items, &libcore.NetworkInterface{
			Index:     p.Index,
			MTU:       p.MTU,
			Name:      p.Name,
			Flags:     p.Flags,
			Type:      p.Type,
			Metered:   p.Metered,
			Addresses: &jniStringIterator{items: p.Addresses},
			DNSServer: &jniStringIterator{items: p.DNSServers},
		})
	}
	return &jniNetIfIterator{items: items}, nil
}

func (b *jniPlatformBridge) Raw() bool {
	return C.sb_cb_local_dns_raw() != 0
}

func (b *jniPlatformBridge) NetworkHandle() int64 {
	return int64(C.sb_cb_local_dns_network_handle())
}

func (b *jniPlatformBridge) Lookup(ctx *libcore.ExchangeContext, network string, domain string) error {
	cn := C.CString(network)
	cd := C.CString(domain)
	defer C.free(unsafe.Pointer(cn))
	defer C.free(unsafe.Pointer(cd))
	var cErr *C.char
	res := takeCString(C.sb_cb_local_dns_lookup(cn, cd, &cErr))
	if err := takeCErr(cErr); err != nil {
		ctx.ErrorCode(2)
		return err
	}
	ctx.Success(res)
	return nil
}

func (b *jniPlatformBridge) Exchange(ctx *libcore.ExchangeContext, message []byte) error {
	ctx.ErrorCode(2)
	return errors.New("exchange unsupported")
}

type subDnsPlatform struct {
	queryId int64
}

func (p *subDnsPlatform) AutoDetectInterfaceControl(fd int32) error {
	var cErr *C.char
	rc := C.sb_cb_sub_dns_protect(C.int64_t(p.queryId), C.int(fd), &cErr)
	if err := takeCErr(cErr); err != nil {
		return err
	}
	if rc != 0 {
		return errors.New("subDnsProtect failed")
	}
	return nil
}

// --- Exported C-ABI Functions ---

//export SBAbiVersion
func SBAbiVersion() C.int {
	return C.int(singBoxAbiVersion)
}

//export SBVersion
func SBVersion() *C.char {
	return C.CString(libcore.VersionBox())
}

//export SBInitPlatform
func SBInitPlatform(process, cachePath, internalAssets, externalAssets *C.char, maxLogSizeKb, logEnable C.int) *C.char {
	defer func() {
		_ = recover()
	}()
	libcore.InitCore(
		C.GoString(process),
		C.GoString(cachePath),
		C.GoString(internalAssets),
		C.GoString(externalAssets),
		int32(maxLogSizeKb),
		logEnable != 0,
		globalBridge,
		globalBridge,
		globalBridge,
	)
	libcore.SetNetworkPlatformInterface(globalBridge)
	return C.CString("")
}

//export SBSetNetworkChangeResetConnections
func SBSetNetworkChangeResetConnections(enable C.int) {
	libcore.SetNetworkChangeResetConnections(enable != 0)
}

//export SBResetAllConnections
func SBResetAllConnections(system C.int) {
	libcore.ResetAllConnections(system != 0)
}

//export SBUpdateDefaultInterface
func SBUpdateDefaultInterface(monitorId C.int64_t, name *C.char, index C.int) {
	monMu.RLock()
	listener := monitors[int64(monitorId)]
	monMu.RUnlock()
	if listener != nil {
		listener.UpdateDefaultInterface(C.GoString(name), int32(index))
	}
}

//export SBBoxCreate
func SBBoxCreate(config *C.char, isTest C.int) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = jsonErr(fmt.Errorf("native panic: %v", r))
		}
	}()
	var box *libcore.BoxInstance
	var err error
	if isTest != 0 {
		box, err = libcore.NewTestSingBoxInstance(C.GoString(config), globalBridge)
	} else {
		box, err = libcore.NewSingBoxInstance(C.GoString(config), globalBridge)
	}
	if err != nil {
		return jsonErr(err)
	}
	id := handleSeq.Add(1)
	boxMu.Lock()
	boxes[id] = box
	boxMu.Unlock()
	return jsonOk(id)
}

func getBox(handle int64) *libcore.BoxInstance {
	boxMu.RLock()
	b := boxes[handle]
	boxMu.RUnlock()
	return b
}

//export SBBoxSetV2rayStats
func SBBoxSetV2rayStats(handle C.int64_t, tags *C.char) {
	if b := getBox(int64(handle)); b != nil {
		b.SetV2rayStats(C.GoString(tags))
	}
}

//export SBBoxSetAsMain
func SBBoxSetAsMain(handle C.int64_t) {
	if b := getBox(int64(handle)); b != nil {
		b.SetAsMain()
	}
}

//export SBBoxStart
func SBBoxStart(handle C.int64_t) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = C.CString(fmt.Sprintf("native panic: %v", r))
		}
	}()
	b := getBox(int64(handle))
	if b == nil {
		return C.CString("invalid box handle")
	}
	if err := b.Start(); err != nil {
		return C.CString(err.Error())
	}
	return C.CString("")
}

//export SBBoxClose
func SBBoxClose(handle C.int64_t) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = C.CString(fmt.Sprintf("native panic: %v", r))
		}
	}()
	b := getBox(int64(handle))
	if b == nil {
		return C.CString("")
	}
	if err := b.Close(); err != nil {
		return C.CString(err.Error())
	}
	return C.CString("")
}

//export SBBoxRelease
func SBBoxRelease(handle C.int64_t) {
	boxMu.Lock()
	delete(boxes, int64(handle))
	boxMu.Unlock()
}

//export SBBoxQueryStats
func SBBoxQueryStats(handle C.int64_t, tag, direction *C.char) C.int64_t {
	b := getBox(int64(handle))
	if b == nil {
		return 0
	}
	return C.int64_t(b.QueryStats(C.GoString(tag), C.GoString(direction)))
}

//export SBBoxSelectOutbound
func SBBoxSelectOutbound(handle C.int64_t, tag *C.char) C.int {
	b := getBox(int64(handle))
	if b == nil {
		return 0
	}
	if b.SelectOutbound(C.GoString(tag)) {
		return 1
	}
	return 0
}

//export SBBoxSelectGroupOutbound
func SBBoxSelectGroupOutbound(handle C.int64_t, groupTag, tag *C.char) C.int {
	b := getBox(int64(handle))
	if b == nil {
		return 0
	}
	if b.SelectGroupOutbound(C.GoString(groupTag), C.GoString(tag)) {
		return 1
	}
	return 0
}

//export SBBoxApplyUrlTestResults
func SBBoxApplyUrlTestResults(handle C.int64_t, groupTag, resultsTsv *C.char, isAuto C.int) *C.char {
	b := getBox(int64(handle))
	if b == nil {
		return C.CString("")
	}
	if isAuto != 0 {
		return C.CString(b.ApplyAutoURLTestResults(C.GoString(groupTag), C.GoString(resultsTsv)))
	}
	return C.CString(b.ApplyURLTestResults(C.GoString(groupTag), C.GoString(resultsTsv)))
}

//export SBBoxUrlTestTouch
func SBBoxUrlTestTouch(handle C.int64_t, groupTag *C.char) {
	if b := getBox(int64(handle)); b != nil {
		b.URLTestTouch(C.GoString(groupTag))
	}
}

//export SBBoxUrlTestDueIn
func SBBoxUrlTestDueIn(handle C.int64_t, groupTag *C.char) C.int64_t {
	b := getBox(int64(handle))
	if b == nil {
		return -1
	}
	return C.int64_t(b.URLTestDueIn(C.GoString(groupTag)))
}

//export SBBoxUrlTestInFlight
func SBBoxUrlTestInFlight(handle C.int64_t, groupTag *C.char) C.int {
	b := getBox(int64(handle))
	if b == nil {
		return 0
	}
	if b.URLTestInFlight(C.GoString(groupTag)) {
		return 1
	}
	return 0
}

//export SBBoxUrlTestIfDue
func SBBoxUrlTestIfDue(handle C.int64_t, groupTag *C.char, idleLimitMs C.int64_t) C.int {
	b := getBox(int64(handle))
	if b == nil {
		return 0
	}
	if b.URLTestIfDue(C.GoString(groupTag), int64(idleLimitMs)) {
		return 1
	}
	return 0
}

//export SBBoxUrlTestRoundInfo
func SBBoxUrlTestRoundInfo(handle C.int64_t, groupTag *C.char) *C.char {
	b := getBox(int64(handle))
	if b == nil {
		return C.CString("")
	}
	return C.CString(b.URLTestRoundInfo(C.GoString(groupTag)))
}

//export SBBoxSleep
func SBBoxSleep(handle C.int64_t) {
	if b := getBox(int64(handle)); b != nil {
		b.Sleep()
	}
}

//export SBBoxWake
func SBBoxWake(handle C.int64_t) {
	if b := getBox(int64(handle)); b != nil {
		b.Wake()
	}
}

//export SBUrlTestSingle
func SBUrlTestSingle(handle C.int64_t, url *C.char, timeoutMs C.int) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = jsonErr(fmt.Errorf("native panic: %v", r))
		}
	}()
	b := getBox(int64(handle))
	if b == nil {
		return jsonErr(errors.New("invalid box handle"))
	}
	latency, err := libcore.UrlTestSingle(b, C.GoString(url), int32(timeoutMs))
	if err != nil {
		return jsonErr(err)
	}
	return jsonOk(latency)
}

//export SBUrlTestDetail
func SBUrlTestDetail(handle C.int64_t, url *C.char, timeoutMs C.int) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = jsonErr(fmt.Errorf("native panic: %v", r))
		}
	}()
	b := getBox(int64(handle))
	if b == nil {
		return jsonErr(errors.New("invalid box handle"))
	}
	detail, err := libcore.UrlTestDetail(b, C.GoString(url), int32(timeoutMs))
	if err != nil {
		return jsonErr(err)
	}
	return jsonOk(map[string]any{
		"latency":  detail.Latency,
		"fallback": detail.Fallback,
		"link":     detail.Link,
	})
}

//export SBSpeedTestCreate
func SBSpeedTestCreate(profileKey, config, mode *C.char, timeoutMs C.int, serverList, fallbackList, downloadUrl *C.char) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = jsonErr(fmt.Errorf("native panic: %v", r))
		}
	}()
	session, err := libcore.NewSpeedTestSession(
		C.GoString(profileKey),
		C.GoString(config),
		globalBridge,
		C.GoString(mode),
		int32(timeoutMs),
		C.GoString(serverList),
		C.GoString(fallbackList),
		C.GoString(downloadUrl),
	)
	if err != nil {
		return jsonErr(err)
	}
	id := handleSeq.Add(1)
	speedMu.Lock()
	speeds[id] = session
	speedMu.Unlock()
	return jsonOk(id)
}

//export SBSpeedTestStart
func SBSpeedTestStart(handle C.int64_t) *C.char {
	speedMu.RLock()
	s := speeds[int64(handle)]
	speedMu.RUnlock()
	if s == nil {
		return C.CString("invalid speed test handle")
	}
	if err := s.Start(); err != nil {
		return C.CString(err.Error())
	}
	return C.CString("")
}

//export SBSpeedTestResult
func SBSpeedTestResult(handle C.int64_t) *C.char {
	speedMu.RLock()
	s := speeds[int64(handle)]
	speedMu.RUnlock()
	if s == nil {
		return jsonErr(errors.New("invalid speed test handle"))
	}
	r := s.GetResult()
	return jsonOk(map[string]any{
		"stage":                 r.Stage,
		"downloadBitsPerSecond": r.DownloadBitsPerSecond,
		"uploadBitsPerSecond":   r.UploadBitsPerSecond,
		"latencyMs":             r.LatencyMs,
		"error":                 r.Error,
		"done":                  r.Done,
	})
}

//export SBSpeedTestCancel
func SBSpeedTestCancel(handle C.int64_t) {
	speedMu.RLock()
	s := speeds[int64(handle)]
	speedMu.RUnlock()
	if s != nil {
		s.Cancel()
	}
}

//export SBSpeedTestClose
func SBSpeedTestClose(handle C.int64_t) {
	speedMu.Lock()
	s := speeds[int64(handle)]
	delete(speeds, int64(handle))
	speedMu.Unlock()
	if s != nil {
		_ = s.Close()
	}
}

//export SBStunTest
func SBStunTest(server *C.char) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = jsonErr(fmt.Errorf("native panic: %v", r))
		}
	}()
	r := libcore.StunTest(C.GoString(server))
	return jsonOk(map[string]any{
		"success": r.Success,
		"text":    r.Text,
	})
}

//export SBHttpGetViaBox
func SBHttpGetViaBox(url *C.char, timeoutMs C.int) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = jsonErr(fmt.Errorf("native panic: %v", r))
		}
	}()
	_ = timeoutMs
	client := libcore.NewHttpClient()
	defer client.Close()
	client.ModernTLS()
	client.TryBoxOutbound()
	req := client.NewRequest()
	if err := req.SetURL(C.GoString(url)); err != nil {
		return jsonErr(err)
	}
	resp, err := req.Execute()
	if err != nil {
		return jsonErr(err)
	}
	content, err := resp.GetContentString()
	if err != nil {
		return jsonErr(err)
	}
	return jsonOk(content.Value)
}

//export SBSubDnsCreate
func SBSubDnsCreate(protectPath *C.char) C.int64_t {
	id := handleSeq.Add(1)
	q := libcore.NewSubscriptionDNSQuery(C.GoString(protectPath), &subDnsPlatform{queryId: id})
	subDnsMu.Lock()
	subDnss[id] = q
	subDnsMu.Unlock()
	return C.int64_t(id)
}

//export SBSubDnsLookup
func SBSubDnsLookup(handle C.int64_t, serverJson, domain, strategy *C.char) (ret *C.char) {
	defer func() {
		if r := recover(); r != nil {
			ret = jsonErr(fmt.Errorf("native panic: %v", r))
		}
	}()
	subDnsMu.RLock()
	q := subDnss[int64(handle)]
	subDnsMu.RUnlock()
	if q == nil {
		return jsonErr(errors.New("invalid subscription dns handle"))
	}
	out, err := q.Lookup(C.GoString(serverJson), C.GoString(domain), C.GoString(strategy))
	if err != nil {
		return jsonErr(err)
	}
	return jsonOk(out)
}

//export SBSubDnsCancel
func SBSubDnsCancel(handle C.int64_t) {
	subDnsMu.Lock()
	q := subDnss[int64(handle)]
	delete(subDnss, int64(handle))
	subDnsMu.Unlock()
	if q != nil {
		q.Cancel()
	}
}

//export SBFree
func SBFree(p *C.char) {
	if p != nil {
		C.free(unsafe.Pointer(p))
	}
}

func main() {}
