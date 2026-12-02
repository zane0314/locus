package libcore

import (
	"slices"
	"testing"

	"github.com/sagernet/sing-box/adapter"
)

type stubSharedUidPlatform struct {
	uid      int32
	packages string
}

func (s stubSharedUidPlatform) AutoDetectInterfaceControl(fd int32) error { return nil }
func (s stubSharedUidPlatform) OpenTun(singTunOptionsJson, tunPlatformOptionsJson string) (int, error) {
	return 0, nil
}
func (s stubSharedUidPlatform) UseProcFS() bool { return false }
func (s stubSharedUidPlatform) FindConnectionOwner(ipProtocol int32, sourceAddress string, sourcePort int32, destinationAddress string, destinationPort int32) (int32, error) {
	return s.uid, nil
}
func (s stubSharedUidPlatform) PackageNameByUid(uid int32) (string, error) { return s.packages, nil }
func (s stubSharedUidPlatform) UIDByPackageName(packageName string) (int32, error) {
	return s.uid, nil
}
func (s stubSharedUidPlatform) WIFIState() string { return "" }

func TestFindConnectionOwnerPreservesAllSharedUidPackages(t *testing.T) {
	prevIntf := intfBox
	prevProcfs := useProcfs
	t.Cleanup(func() {
		intfBox = prevIntf
		useProcfs = prevProcfs
	})

	useProcfs = false
	intfBox = stubSharedUidPlatform{
		uid:      10123,
		packages: "com.android.providers.media\ncom.android.providers.downloads\ncom.android.providers.downloads.ui\n",
	}
	owner, err := (&boxPlatformInterfaceWrapper{}).FindConnectionOwner(&adapter.FindConnectionOwnerRequest{
		IpProtocol:         6,
		SourceAddress:      "172.19.0.1",
		SourcePort:         40000,
		DestinationAddress: "142.250.0.1",
		DestinationPort:    443,
	})
	if err != nil {
		t.Fatalf("FindConnectionOwner failed: %v", err)
	}
	want := []string{
		"com.android.providers.media",
		"com.android.providers.downloads",
		"com.android.providers.downloads.ui",
	}
	if !slices.Equal(owner.AndroidPackageNames, want) {
		t.Fatalf("AndroidPackageNames = %v, want %v", owner.AndroidPackageNames, want)
	}
}
