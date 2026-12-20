#ifndef LOCUS_SINGBOX_JNI_BRIDGE_H
#define LOCUS_SINGBOX_JNI_BRIDGE_H

#include <jni.h>
#include <stdint.h>

// Callbacks from Go into Kotlin SingBoxPlatformBridge (implemented in jni_bridge.c)
int sb_cb_protect_fd(int fd, char** err_out);
int sb_cb_open_tun(const char* tun_opts, const char* plat_opts, char** err_out);
int sb_cb_use_procfs(void);
int sb_cb_find_connection_owner(int proto, const char* src_addr, int src_port, const char* dst_addr, int dst_port, char** err_out);
char* sb_cb_package_name_by_uid(int uid, char** err_out);
int sb_cb_uid_by_package_name(const char* pkg, char** err_out);
char* sb_cb_wifi_state(void);
int sb_cb_use_official_assets(void);
void sb_cb_on_proxy_selected(const char* selector_tag, const char* tag);
int64_t sb_cb_start_default_interface_monitor(int64_t monitor_id, char** err_out);
void sb_cb_close_default_interface_monitor(int64_t token);
char* sb_cb_get_interfaces_json(char** err_out);
int sb_cb_local_dns_raw(void);
int64_t sb_cb_local_dns_network_handle(void);
char* sb_cb_local_dns_lookup(const char* network, const char* domain, char** err_out);
int sb_cb_sub_dns_protect(int64_t query_id, int fd, char** err_out);

#endif
