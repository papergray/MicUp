#pragma once

#include <jni.h>
#include <atomic>
#include <vector>
#include <memory>
#include <mutex>
#include <string>
#include <cstdint>

namespace micplugin {

enum class PluginFormat { CLAP = 0, LV2 = 1, VST3 = 2 };

struct PluginInstance {
    jlong         handle;
    PluginFormat  format;
    std::string   path;
    std::atomic<bool> enabled{true};
    std::atomic<bool> bypassed{false};  // auto-bypass on sustained timeouts
    std::atomic<int32_t> callCount{0};  // process() calls so far (warm-up window)
    std::atomic<int32_t> overruns{0};   // CONSECUTIVE over-budget process() calls

    // Subclass data pointers
    void* nativeHandle = nullptr;

    virtual ~PluginInstance() = default;
    virtual bool process(float* buf, int32_t frames, int32_t sr) = 0;
    virtual void setParam(int32_t id, float value) {}
    virtual void cleanup() {}
};

struct ClapPluginInstance;
struct Lv2PluginInstance;
struct Vst3PluginInstance;

class PluginHost {
public:
    PluginHost() = default;
    ~PluginHost();

    // Called from audio thread (no locks — uses copy-on-write chain)
    void process(float* buf, int32_t frames, int32_t sampleRate);

    // Called from UI thread
    jlong loadPlugin(const char* path, int32_t formatId, int32_t sampleRate);
    void  unloadPlugin(jlong handle);
    void  setPluginParam(jlong handle, int32_t paramId, float value);
    void  setPluginEnabled(jlong handle, bool enabled);
    void  reorderPlugin(jlong handle, int32_t newPos);
    std::shared_ptr<PluginInstance> findPlugin(jlong handle);

    // Watchdog (fixes #20 "plugins do nothing"): the old 2 ms single-shot limit auto-bypassed a
    // plugin permanently on its very first call, because first-touch page faults of a freshly
    // dlopen()ed library routinely take longer than that. Now: ignore the warm-up calls, judge
    // against the real buffer duration, and only bypass after a sustained run of overruns.
    static constexpr int32_t kWarmupCalls     = 32;
    static constexpr int32_t kMaxOverruns     = 40;
    static constexpr int64_t kMinBudgetNs     = 2'000'000LL;   // never judge tighter than 2 ms

private:
    // Swap chain safely from UI thread
    void commitChain();

    using Chain = std::vector<std::shared_ptr<PluginInstance>>;

    // Audio thread reads an immutable snapshot (no lock, no allocation, no vector copy).
    // UI thread edits pendingChain_ under uiMutex_ and publishes a new snapshot.
    std::shared_ptr<const Chain> active_ = std::make_shared<const Chain>();
    Chain pendingChain_;
    std::mutex uiMutex_;

    jlong nextHandle_ = 1;
};

} // namespace micplugin
