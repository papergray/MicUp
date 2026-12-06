#include "PluginHost.h"
#include "ClapHost.h"
#include "Lv2Host.h"
#include "Vst3Bridge.h"

#include <android/log.h>
#include <time.h>
#include <algorithm>
#include <thread>
#include <chrono>

#define LOG_TAG "MicPlugin.PluginHost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace micplugin {

static int64_t nowNs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1'000'000'000LL + ts.tv_nsec;
}

PluginHost::~PluginHost() {
    std::lock_guard<std::mutex> lock(uiMutex_);
    for (auto& p : pendingChain_) p->cleanup();
    pendingChain_.clear();
    active_ = std::make_shared<const Chain>();
}

void PluginHost::commitChain() {   // caller holds uiMutex_
    std::shared_ptr<const Chain> snap = std::make_shared<const Chain>(pendingChain_);
    std::atomic_store_explicit(&active_, snap, std::memory_order_release);
}

void PluginHost::process(float* buf, int32_t frames, int32_t sampleRate) {
    std::shared_ptr<const Chain> snap = std::atomic_load_explicit(&active_, std::memory_order_acquire);
    if (!snap || snap->empty()) return;

    const int32_t sr = sampleRate > 0 ? sampleRate : 48000;
    const int64_t bufferNs = (int64_t)frames * 1'000'000'000LL / sr;
    const int64_t budgetNs = std::max(kMinBudgetNs, bufferNs);

    for (const auto& plugin : *snap) {
        if (!plugin->enabled.load(std::memory_order_relaxed)) continue;
        if (plugin->bypassed.load(std::memory_order_relaxed)) continue;

        int64_t t0 = nowNs();
        bool ok = plugin->process(buf, frames, sr);
        int64_t elapsed = nowNs() - t0;

        int32_t n = plugin->callCount.fetch_add(1, std::memory_order_relaxed);
        if (!ok) {
            plugin->bypassed.store(true, std::memory_order_relaxed);
            LOGE("Plugin %lld reported process failure - bypassed", (long long)plugin->handle);
            continue;
        }
        if (n < kWarmupCalls) continue;             // page-fault warm-up: don't judge yet
        if (elapsed > budgetNs) {
            if (plugin->overruns.fetch_add(1, std::memory_order_relaxed) + 1 >= kMaxOverruns) {
                plugin->bypassed.store(true, std::memory_order_relaxed);
                LOGE("Plugin %lld too slow (%lld ns vs %lld ns budget) - bypassed",
                     (long long)plugin->handle, (long long)elapsed, (long long)budgetNs);
            }
        } else {
            plugin->overruns.store(0, std::memory_order_relaxed);
        }
    }
}

jlong PluginHost::loadPlugin(const char* path, int32_t formatId, int32_t sampleRate) {
    std::lock_guard<std::mutex> lock(uiMutex_);

    std::shared_ptr<PluginInstance> instance;

    switch (formatId) {
        case 0: instance = ClapHost::load(path, sampleRate); break;
        case 1: instance = Lv2Host::load(path, sampleRate);  break;
        case 2: instance = Vst3Bridge::load(path, sampleRate); break;
        default:
            LOGE("Unknown plugin format: %d", formatId);
            return 0;
    }

    if (!instance) {
        LOGE("Failed to load plugin: %s", path);
        return 0;
    }

    instance->handle = nextHandle_++;
    instance->path   = path;

    pendingChain_.push_back(instance);
    commitChain();

    LOGI("Loaded plugin: %s (handle=%lld)", path, (long long)instance->handle);
    return instance->handle;
}

void PluginHost::unloadPlugin(jlong handle) {
    std::shared_ptr<PluginInstance> victim;
    {
        std::lock_guard<std::mutex> lock(uiMutex_);
        auto it = std::find_if(pendingChain_.begin(), pendingChain_.end(),
            [handle](const auto& p) { return p->handle == handle; });
        if (it == pendingChain_.end()) return;
        victim = *it;
        pendingChain_.erase(it);
        commitChain();
    }
    // The audio thread may still be inside victim->process() on the old snapshot. Destroying
    // the plugin (dlclose!) right now would crash it, so finish teardown shortly afterwards.
    std::thread([victim]() {
        std::this_thread::sleep_for(std::chrono::milliseconds(300));
        victim->cleanup();
    }).detach();
}

void PluginHost::setPluginParam(jlong handle, int32_t paramId, float value) {
    std::lock_guard<std::mutex> lock(uiMutex_);
    for (auto& p : pendingChain_) {
        if (p->handle == handle) {
            p->setParam(paramId, value);
            break;
        }
    }
}

void PluginHost::setPluginEnabled(jlong handle, bool enabled) {
    std::lock_guard<std::mutex> lock(uiMutex_);
    for (auto& p : pendingChain_) {
        if (p->handle == handle) {
            p->enabled.store(enabled, std::memory_order_relaxed);
            return;
        }
    }
}

void PluginHost::reorderPlugin(jlong handle, int32_t newPos) {
    std::lock_guard<std::mutex> lock(uiMutex_);
    auto it = std::find_if(pendingChain_.begin(), pendingChain_.end(),
        [handle](const auto& p){ return p->handle == handle; });
    if (it == pendingChain_.end()) return;
    auto plugin = *it;
    pendingChain_.erase(it);
    newPos = std::max(0, std::min(newPos, (int)pendingChain_.size()));
    pendingChain_.insert(pendingChain_.begin() + newPos, plugin);
    commitChain();
}

} // namespace micplugin

namespace micplugin {
std::shared_ptr<PluginInstance> PluginHost::findPlugin(jlong handle) {
    std::lock_guard<std::mutex> lock(uiMutex_);
    for (auto& p : pendingChain_)
        if (p->handle == handle) return p;
    return nullptr;
}
} // namespace micplugin
