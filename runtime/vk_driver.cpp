// Custom Vulkan driver loader via libadrenotools (BSD-2-Clause) + safe dlopen fallback.
// Supports:
//   PORT_VK_DRIVER=auto    -> Auto-enables bundled Turnip only on Qualcomm Adreno 6xx;
//                             Adreno 7xx/8xx and Mali/other GPUs stay on System Vulkan.
//   PORT_VK_DRIVER=turnip  -> Forces bundled Mesa Turnip (libvulkan_turnip.so) if present.
//   PORT_VK_DRIVER=system  -> Forces Android System Vulkan driver.
//   PORT_VK_DRIVER=custom  -> Loads user-imported driver from PORT_VK_DRIVER_DIR +
//                             PORT_VK_DRIVER_LIB (display name in PORT_VK_DRIVER_NAME).
// Any load or adapter-probe failure falls back safely to System Vulkan without crashing.
#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#ifdef __ANDROID__
#include <android/log.h>
#include <dlfcn.h>
#include <sys/stat.h>
#include <unistd.h>
#ifdef PORT_ADRENOTOOLS
#include <adrenotools/driver.h>
#endif
#endif

namespace {

char g_vk_summary[384] = "Vulkan driver: System (default)";
void *g_custom_gipa = nullptr;
uint32_t g_active_api_version = 0;

void set_summary(const char *fmt, const char *a, const char *b = "", const char *c = "") {
    std::snprintf(g_vk_summary, sizeof(g_vk_summary), fmt, a ? a : "", b ? b : "", c ? c : "");
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO, "burnoutport", "%s", g_vk_summary);
#endif
}

#ifdef __ANDROID__
typedef void (*PFN_vkVoid)(void);
typedef PFN_vkVoid (*PFN_vkGipa)(void *, const char *);
typedef int32_t (*PFN_vkCreateInst)(const void *, const void *, void **);
typedef void (*PFN_vkDestroyInst)(void *, const void *);
typedef int32_t (*PFN_vkEnumDevs)(void *, uint32_t *, void **);
typedef void (*PFN_vkGetProps)(void *, void *);

struct VkAppInfoMin {
    uint32_t sType;
    const void *pNext;
    const char *pApplicationName;
    uint32_t applicationVersion;
    const char *pEngineName;
    uint32_t engineVersion;
    uint32_t apiVersion;
};

struct VkInstCreateInfoMin {
    uint32_t sType;
    const void *pNext;
    uint32_t flags;
    const void *pApplicationInfo;
    uint32_t enabledLayerCount;
    const char *const *ppEnabledLayerNames;
    uint32_t enabledExtensionCount;
    const char *const *ppEnabledExtensionNames;
};

struct VkPhysDevPropsMin {
    uint32_t apiVersion;
    uint32_t driverVersion;
    uint32_t vendorID;
    uint32_t deviceID;
    uint32_t deviceType;
    char deviceName[256];
    uint8_t rest[768];
};

static bool probe_driver_adapter(void *gipa_raw, std::string *out_name,
                                 uint32_t *out_api, uint32_t *out_vendor) {
    if (out_api) *out_api = 0;
    if (out_vendor) *out_vendor = 0;
    auto gipa = reinterpret_cast<PFN_vkGipa>(gipa_raw);
    if (!gipa) return false;
    auto create_inst = reinterpret_cast<PFN_vkCreateInst>(gipa(nullptr, "vkCreateInstance"));
    if (!create_inst) return false;

    VkAppInfoMin app{0, nullptr, "BurnoutPort", 1, "BurnoutPort", 1, (1u << 22) | (1u << 12)};
    VkInstCreateInfoMin ci{1, nullptr, 0, &app, 0, nullptr, 0, nullptr};
    void *inst = nullptr;
    if (create_inst(&ci, nullptr, &inst) != 0 || !inst) return false;

    auto destroy_inst = reinterpret_cast<PFN_vkDestroyInst>(gipa(inst, "vkDestroyInstance"));
    auto enum_devs = reinterpret_cast<PFN_vkEnumDevs>(gipa(inst, "vkEnumeratePhysicalDevices"));
    auto get_props = reinterpret_cast<PFN_vkGetProps>(gipa(inst, "vkGetPhysicalDeviceProperties"));

    uint32_t count = 0;
    bool ok = enum_devs && enum_devs(inst, &count, nullptr) == 0 && count > 0;
    if (ok && get_props) {
        void *dev = nullptr;
        uint32_t one = 1;
        if (enum_devs(inst, &one, &dev) == 0 && dev) {
            VkPhysDevPropsMin props{};
            get_props(dev, &props);
            props.deviceName[sizeof(props.deviceName) - 1] = '\0';
            if (out_name) *out_name = props.deviceName;
            if (out_api) *out_api = props.apiVersion;
            if (out_vendor) *out_vendor = props.vendorID;
        }
    }
    if (destroy_inst) destroy_inst(inst, nullptr);
    return ok;
}

static std::string read_kgsl_model() {
    FILE *fp = std::fopen("/sys/class/kgsl/kgsl-3d0/gpu_model", "r");
    if (!fp) return {};
    char buf[128]{};
    size_t n = std::fread(buf, 1, sizeof(buf) - 1, fp);
    std::fclose(fp);
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r' || buf[n - 1] == ' ')) --n;
    return std::string(buf, n);
}

static std::string query_system_vulkan_gpu(uint32_t *out_vendor, uint32_t *out_api) {
    if (out_vendor) *out_vendor = 0;
    if (out_api) *out_api = 0;
    void *sys_vk = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!sys_vk) return {};
    void *gipa = dlsym(sys_vk, "vkGetInstanceProcAddr");
    std::string name;
    if (gipa) probe_driver_adapter(gipa, &name, out_api, out_vendor);
    dlclose(sys_vk);
    return name;
}

// Auto-Turnip for Burnout Paradise: enable only on Qualcomm Adreno 6xx where
// older proprietary Vulkan drivers struggle with DXVK; Adreno 7xx/8xx & Mali stay on System.
static bool is_turnip_auto_gpu(const std::string &raw, uint32_t vendor_id) {
    if (vendor_id != 0 && vendor_id != 0x5143) return false; // 0x5143 = Qualcomm
    std::string lower;
    lower.reserve(raw.size());
    for (char c : raw) lower.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
    size_t pos = lower.find("adreno");
    if (pos == std::string::npos) return false;
    pos += 6;
    while (pos < lower.size() && !std::isdigit(static_cast<unsigned char>(lower[pos]))) ++pos;
    if (pos >= lower.size()) return false;
    return lower[pos] == '6';
}

static std::string discover_hooks_dir() {
    const char *env_dir = std::getenv("PORT_LIB_DIR");
    if (env_dir && env_dir[0] == '/') {
        std::string s(env_dir);
        if (s.back() != '/') s += '/';
        if (access((s + "libmain_hook.so").c_str(), R_OK) == 0 ||
            access((s + "libhook_impl.so").c_str(), R_OK) == 0) {
            return s;
        }
    }
    Dl_info dli{};
    if (dladdr(reinterpret_cast<const void *>(&discover_hooks_dir), &dli) && dli.dli_fname && dli.dli_fname[0] == '/') {
        std::string s(dli.dli_fname);
        auto slash = s.rfind('/');
        if (slash != std::string::npos) {
            s.resize(slash + 1);
            return s;
        }
    }
    return {};
}
#endif

} // namespace

extern "C" void port_load_custom_vulkan_driver(void) {
    g_custom_gipa = nullptr;
    g_active_api_version = 0;
#ifdef __ANDROID__
    std::string hooks = discover_hooks_dir();
    const char *temp_dir = std::getenv("PORT_CACHE_DIR");
    if (temp_dir && *temp_dir) mkdir(temp_dir, 0770);

    std::string drv_dir, drv_lib, detected_gpu, custom_label;
    bool is_custom = false;
    const char *mode = std::getenv("PORT_VK_DRIVER");
    if (!mode || !*mode) mode = "auto";
    const char *ext_dir = std::getenv("PORT_VK_DRIVER_DIR");
    const char *ext_lib = std::getenv("PORT_VK_DRIVER_LIB");
    const char *ext_name = std::getenv("PORT_VK_DRIVER_NAME");

    if ((std::strcmp(mode, "custom") == 0) ||
        (ext_dir && *ext_dir && ext_lib && *ext_lib &&
         std::strcmp(mode, "system") != 0 && std::strcmp(mode, "turnip") != 0)) {
        if (!ext_dir || !*ext_dir || !ext_lib || !*ext_lib) {
            set_summary("Vulkan driver: System fallback (custom driver not configured)", "");
            return;
        }
        is_custom = true;
        drv_dir = ext_dir;
        drv_lib = ext_lib;
        custom_label = (ext_name && *ext_name) ? ext_name : ext_lib;
        std::string full_path = drv_dir;
        if (!full_path.empty() && full_path.back() != '/') full_path += '/';
        full_path += drv_lib;
        if (access(full_path.c_str(), R_OK) != 0) {
            set_summary("Vulkan driver: System fallback (custom driver missing: '%s')", full_path.c_str());
            return;
        }
        detected_gpu = custom_label;
    } else if (std::strcmp(mode, "system") == 0) {
        uint32_t vendor = 0, api = 0;
        std::string gpu = query_system_vulkan_gpu(&vendor, &api);
        g_active_api_version = api;
        set_summary("Vulkan driver: System (manually selected, gpu='%s')", gpu.c_str());
        return;
    } else {
        std::string bundled = hooks.empty() ? std::string() : (hooks + "libvulkan_turnip.so");
        if (bundled.empty() || access(bundled.c_str(), R_OK) != 0) {
            uint32_t vendor = 0, api = 0;
            std::string gpu = query_system_vulkan_gpu(&vendor, &api);
            g_active_api_version = api;
            set_summary("Vulkan driver: System (no bundled Turnip, gpu='%s')", gpu.c_str());
            return;
        }
        if (std::strcmp(mode, "turnip") == 0) {
            detected_gpu = "manual";
            drv_dir = hooks;
            drv_lib = "libvulkan_turnip.so";
        } else {
            uint32_t vendor = 0, api = 0;
            detected_gpu = read_kgsl_model();
            std::string vk_gpu = query_system_vulkan_gpu(&vendor, &api);
            if (detected_gpu.empty()) detected_gpu = vk_gpu;
            if (!is_turnip_auto_gpu(detected_gpu, vendor)) {
                g_active_api_version = api;
                set_summary("Vulkan driver: System (auto, gpu='%s')", detected_gpu.c_str());
                return;
            }
            __android_log_print(ANDROID_LOG_INFO, "burnoutport",
                "Vulkan driver: auto-selecting bundled Mesa Turnip for '%s'", detected_gpu.c_str());
            drv_dir = hooks;
            drv_lib = "libvulkan_turnip.so";
        }
    }

    if (!drv_dir.empty() && drv_dir.back() != '/') drv_dir += '/';
    std::string full_path = drv_dir + drv_lib;
    void *h = nullptr;
    const char *load_via = "none";
#ifdef PORT_ADRENOTOOLS
    if (!hooks.empty()) {
        h = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM,
            temp_dir && *temp_dir ? temp_dir : nullptr,
            hooks.c_str(), drv_dir.c_str(), drv_lib.c_str(), nullptr, nullptr);
        if (h) load_via = "adrenotools";
        else __android_log_print(ANDROID_LOG_WARN, "burnoutport",
            "Vulkan driver: adrenotools_open_libvulkan returned NULL for '%s' (hooks='%s')",
            full_path.c_str(), hooks.c_str());
    }
#endif
    if (!h) {
        // Fallback to direct dlopen for non-Adrenotools/standard ICD .so drivers.
        h = dlopen(full_path.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (h) load_via = "dlopen";
    }
    if (h) {
        void *fn = dlsym(h, "vkGetInstanceProcAddr");
        std::string vk_name;
        uint32_t api = 0, vendor = 0;
        if (fn && probe_driver_adapter(fn, &vk_name, &api, &vendor)) {
            g_custom_gipa = fn;
            g_active_api_version = api;
            if (is_custom) {
                set_summary("Vulkan driver: Custom ('%s', vk='%s', via=%s)",
                    custom_label.c_str(), vk_name.empty() ? drv_lib.c_str() : vk_name.c_str(), load_via);
            } else {
                set_summary("Vulkan driver: Bundled Turnip ('%s', detected='%s', via=%s)",
                    vk_name.empty() ? drv_lib.c_str() : vk_name.c_str(), detected_gpu.c_str(), load_via);
            }
        } else {
            dlclose(h);
            set_summary("Vulkan driver: System fallback (%s 0 adapters via %s, path='%s')",
                is_custom ? custom_label.c_str() : "Turnip", load_via, full_path.c_str());
        }
    } else {
        set_summary("Vulkan driver: System fallback (%s load failed, path='%s')",
            is_custom ? custom_label.c_str() : "Turnip", full_path.c_str());
    }
#endif
}

extern "C" void *port_vulkan_custom_gipa(void) { return g_custom_gipa; }
extern "C" uint32_t port_vulkan_active_api_version(void) { return g_active_api_version; }
extern "C" const char *port_vulkan_driver_summary(void) { return g_vk_summary; }
