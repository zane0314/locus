//go:build android

package libcore

// Built-in geoip.db.xz, geosite.db.xz, and yacd.zip extraction is handled on the
// Kotlin side (BundledAssetsExtractor + RustCore.unxz) prior to nativeInitPlatform,
// eliminating the gomobile golang.org/x/mobile/asset dependency.
func extractAssets() {}
