#include "QuadInput.h"

#include <aidl/android/hardware/audio/effect/BnEffect.h>
#include <aidl/android/hardware/audio/effect/DefaultExtension.h>
#include <fmq/AidlMessageQueue.h>
#include <fmq/EventFlag.h>
#include <system/audio_effects/aidl_effects_utils.h>
#include <dlfcn.h>
#include <android/log.h>
#include <atomic>
#include <cstring>
#include <memory>
#include <mutex>
#include <optional>
#include <set>
#include <thread>
#include <vector>

using namespace aidl::android::hardware::audio::effect;
using namespace aidl::android::media::audio::common;
using aidl::android::hardware::common::fmq::SynchronizedReadWrite;
using StatusMQ = android::AidlMessageQueue<IEffect::Status, SynchronizedReadWrite>;
using DataMQ = android::AidlMessageQueue<float, SynchronizedReadWrite>;
using EventFlag = android::hardware::EventFlag;

namespace {
using Create = binder_exception_t (*)(const AudioUuid*, std::shared_ptr<IEffect>*);
using Query = binder_exception_t (*)(const AudioUuid*, Descriptor*);
void* library() {
    static void* handle = dlopen("/vendor/lib64/soundfx/libswdapaidl.so", RTLD_NOW | RTLD_LOCAL);
    return handle;
}
ndk::ScopedAStatus invalid() {
    return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_ARGUMENT);
}
int channels(const AudioChannelLayout& layout) {
    if (layout.getTag() != AudioChannelLayout::layoutMask) return 0;
    int mask = layout.get<AudioChannelLayout::layoutMask>();
    return mask == 3 ? 2 : mask == 0x33 ? 4 : 0;
}
bool valid(const Parameter::Common& c) {
    return channels(c.input.base.channelMask) != 0 &&
            channels(c.input.base.channelMask) == channels(c.output.base.channelMask) &&
            c.input.base.format.pcm == PcmType::FLOAT_32_BIT &&
            c.output.base.format.pcm == PcmType::FLOAT_32_BIT &&
            c.input.base.sampleRate == c.output.base.sampleRate &&
            c.input.base.sampleRate > 0 && c.input.frameCount > 0 &&
            c.input.frameCount <= 8192 && c.output.frameCount == c.input.frameCount;
}
Parameter::Common mapped(Parameter::Common c) {
    c.input.base.channelMask = AudioChannelLayout::make<AudioChannelLayout::layoutMask>(3);
    return c;
}

// DMS stores the master switch but does not bypass the music effects that
// audio policy starts. Use the engine's crossfade so the quad output stays
// connected. Keep DMS calls and parameter changes off the PCM worker.
constexpr int32_t kDapValues = 5;
constexpr int32_t kSetBypass = 18;

// The AIDL vendor payload holds an effect_param_t followed by a 32-bit
// parameter key and its value words.
VendorExtension vendorData(std::initializer_list<int32_t> words) {
    DefaultExtension data;
    data.bytes.resize(words.size() * sizeof(int32_t));
    std::memcpy(data.bytes.data(), words.begin(), data.bytes.size());
    VendorExtension ext;
    ext.extension.setParcelable(data);
    return ext;
}

std::optional<bool> masterValue(const Parameter& p, bool write) {
    if (p.getTag() != Parameter::specific) return {};
    const auto& specific = p.get<Parameter::specific>();
    if (specific.getTag() != Parameter::Specific::vendorEffect) return {};
    const auto& ext = specific.get<Parameter::Specific::vendorEffect>();
    std::optional<DefaultExtension> data;
    int32_t words[7];
    if (ext.extension.getParcelable(&data) != STATUS_OK || !data ||
            data->bytes.size() != sizeof(words)) return {};
    std::memcpy(words, data->bytes.data(), sizeof(words));
    // effect_param_t::status is a reply field. AudioEffect JNI leaves it
    // uninitialized on SET_PARAM, even when the vendor accepts the write.
    if (!write && words[0] != 0) return {};
    if (words[1] != 4 || words[2] != 12 || words[3] != kDapValues) return {};
    // Master writes carry [enable command, count, value]. Reads return
    // the value in the first word. Profile and EQ writes must not toggle DAP.
    if (write && (words[4] != 0 || words[5] != 1)) return {};
    const int32_t value = write ? words[6] : words[4];
    if (value != 0 && value != 1) return {};
    return value == 1;
}

std::optional<bool> readMaster(IEffect& engine) {
    Parameter p;
    auto id = Parameter::Id::make<Parameter::Id::vendorEffectTag>(
            vendorData({0, 4, 12, kDapValues, 0, 0, 0}));
    if (!engine.getParameter(id, &p).isOk()) return {};
    return masterValue(p, false);
}

ndk::ScopedAStatus applyMaster(IEffect& engine, bool enabled) {
    auto ext = vendorData({0, 4, 4, kSetBypass, enabled ? 0 : 1});
    auto specific = Parameter::Specific::make<Parameter::Specific::vendorEffect>(ext);
    auto result = engine.setParameter(Parameter::make<Parameter::specific>(specific));
    if (!result.isOk()) {
        __android_log_print(ANDROID_LOG_WARN, "MalbecDapBridge", "DAP bypass failed: %s",
                result.getDescription().c_str());
    }
    return result;
}

// The factory hosts session zero and the individual music effects together.
// Only control paths take this lock, always after their own bridge mutex.
std::mutex gMasterMutex;
std::set<std::weak_ptr<IEffect>, std::owner_less<std::weak_ptr<IEffect>>> gPlaying;
std::optional<bool> gLastMaster;

ndk::ScopedAStatus setMaster(IEffect& control, const Parameter& p, bool enabled) {
    std::lock_guard lock(gMasterMutex);
    std::vector<std::shared_ptr<IEffect>> active;
    for (auto it = gPlaying.begin(); it != gPlaying.end(); ) {
        if (auto engine = it->lock()) {
            active.push_back(std::move(engine));
            ++it;
        } else {
            it = gPlaying.erase(it);
        }
    }
    if (active.empty()) {
        auto result = control.setParameter(p);
        if (result.isOk()) gLastMaster = enabled;
        return result;
    }
    const auto previous = readMaster(control);
    if (!previous) return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_STATE);

    // Save the switch only after every active session accepts the change.
    // On failure restore the sessions already updated and return the original
    // error to AudioEffect so Settings can show the failure and re-read DMS.
    auto result = ndk::ScopedAStatus::ok();
    size_t updated = 0;
    for (; updated < active.size(); ++updated) {
        result = applyMaster(*active[updated], enabled);
        if (!result.isOk()) break;
    }
    if (result.isOk()) result = control.setParameter(p);
    if (result.isOk()) {
        gLastMaster = enabled;
    } else {
        for (size_t i = 0; i < updated; ++i) {
            applyMaster(*active[i], *previous);
        }
    }
    return result;
}

ndk::ScopedAStatus musicCommand(const std::shared_ptr<IEffect>& engine, CommandId id) {
    std::lock_guard lock(gMasterMutex);
    if (id == CommandId::START) {
        // Configure bypass before starting so a rejected command cannot
        // leave the engine processing while the bridge reports IDLE.
        auto enabled = readMaster(*engine);
        if (enabled) {
            gLastMaster = *enabled;
        } else {
            __android_log_print(ANDROID_LOG_WARN, "MalbecDapBridge",
                    "Failed to read Dolby master state on START");
            enabled = gLastMaster;
        }
        if (enabled) {
            auto result = applyMaster(*engine, *enabled);
            if (!result.isOk()) return result;
        }
    } else if (id == CommandId::STOP || id == CommandId::RESET) {
        gPlaying.erase(engine);
    }
    auto result = engine->command(id);
    if (result.isOk() && id == CommandId::START) {
        gPlaying.insert(engine);
    }
    return result;
}

class Bridge final : public BnEffect {
public:
    explicit Bridge(std::shared_ptr<IEffect> engine) : mEngine(std::move(engine)) {}
    ~Bridge() override {
        command(CommandId::STOP);
        {
            std::lock_guard lock(mMutex);
            if (mState == State::PROCESSING) mState = State::IDLE;
        }
        close();
        if (mWorker.joinable()) {
            mExit = true;
            if (mFlag) mFlag->wake(kEventFlagDataMqNotEmpty);
            mWorker.join();
        }
        {
            std::lock_guard lock(gMasterMutex);
            gPlaying.erase(mEngine);
        }
        if (mFlag) EventFlag::deleteEventFlag(&mFlag);
        if (mInnerFlag) EventFlag::deleteEventFlag(&mInnerFlag);
    }
    ndk::ScopedAStatus open(const Parameter::Common& c,
            const std::optional<Parameter::Specific>& specific, OpenEffectReturn* out) override {
        std::lock_guard lock(mMutex);
        if (!valid(c) || mClosing) return invalid();
        if (mState != State::INIT) { describe(out); return ndk::ScopedAStatus::ok(); }
        OpenEffectReturn inner;
        auto result = mEngine->open(mapped(c), specific, &inner);
        if (!result.isOk()) return result;
        if (!innerQueues(inner)) { mEngine->close(); return invalid(); }
        mStatus = std::make_unique<StatusMQ>(1, true);
        if (!mStatus->isValid() || EventFlag::createEventFlag(mStatus->getEventFlagWord(), &mFlag) != 0) {
            mEngine->close(); return invalid();
        }
        if (!dataQueues(c)) { mEngine->close(); return invalid(); }
        mState = State::IDLE;
        mExit = false;
        mReady = true;
        describe(out);
        mWorker = std::thread([this] { run(); });
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus close() override {
        {
            std::lock_guard lock(mMutex);
            if (mState == State::INIT) return ndk::ScopedAStatus::ok();
            if (mState == State::PROCESSING || mClosing) return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_STATE);
            mClosing = true;
            mExit = true;
            mFlag->wake(kEventFlagDataMqNotEmpty);
        }
        if (mWorker.joinable()) mWorker.join();
        std::lock_guard lock(mMutex);
        {
            std::lock_guard masterLock(gMasterMutex);
            gPlaying.erase(mEngine);
        }
        auto result = mEngine->close();
        EventFlag::deleteEventFlag(&mFlag);
        EventFlag::deleteEventFlag(&mInnerFlag);
        mStatus.reset(); mInput.reset(); mOutput.reset();
        mInnerStatus.reset(); mInnerInput.reset(); mInnerOutput.reset();
        mCommon = {};
        mState = State::INIT;
        mClosing = false;
        return result;
    }
    ndk::ScopedAStatus getDescriptor(Descriptor* out) override { return mEngine->getDescriptor(out); }
    ndk::ScopedAStatus getState(State* out) override {
        std::lock_guard lock(mMutex); *out = mState; return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus command(CommandId id) override {
        std::lock_guard lock(mMutex);
        if (mState == State::INIT || mClosing) return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_STATE);
        auto result = mCommon.session > 0 ? musicCommand(mEngine, id) : mEngine->command(id);
        if (!result.isOk()) return result;
        mState = id == CommandId::START ? State::PROCESSING : State::IDLE;
        if (id == CommandId::RESET) {
            mInput->read(mWork.data(), mInput->availableToRead());
            mOutput->read(mWork.data(), mOutput->availableToRead());
            IEffect::Status stale;
            mStatus->read(&stale, mStatus->availableToRead());
            mFault = false;
        }
        return result;
    }
    ndk::ScopedAStatus setParameter(const Parameter& p) override {
        std::lock_guard lock(mMutex);
        if (mClosing) return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_STATE);
        if (p.getTag() != Parameter::common) {
            if (mState != State::INIT) {
                if (auto enabled = masterValue(p, true)) return setMaster(*mEngine, p, *enabled);
            }
            return mEngine->setParameter(p);
        }
        const auto& c = p.get<Parameter::common>();
        if (!valid(c) || mState == State::INIT || c.session != mCommon.session) return invalid();
        if (c == mCommon) return ndk::ScopedAStatus::ok();
        auto result = mEngine->setParameter(Parameter::make<Parameter::common>(mapped(c)));
        if (!result.isOk()) return result;
        OpenEffectReturn inner;
        result = mEngine->reopen(&inner);
        if (!result.isOk() || !innerQueues(inner) || !dataQueues(c)) return invalid();
        mReady = false;
        mFlag->wake(kEventFlagDataMqUpdate);
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus getParameter(const Parameter::Id& id, Parameter* out) override {
        std::lock_guard lock(mMutex);
        if (id.getTag() == Parameter::Id::commonTag &&
                id.get<Parameter::Id::commonTag>() == Parameter::common) {
            *out = Parameter::make<Parameter::common>(mCommon);
            return ndk::ScopedAStatus::ok();
        }
        return mEngine->getParameter(id, out);
    }
    ndk::ScopedAStatus reopen(OpenEffectReturn* out) override {
        std::lock_guard lock(mMutex);
        if (mState == State::INIT || mClosing) return invalid();
        describe(out); mReady = true; return ndk::ScopedAStatus::ok();
    }
private:
    bool innerQueues(const OpenEffectReturn& q) {
        if (mInnerFlag) EventFlag::deleteEventFlag(&mInnerFlag);
        mInnerStatus = std::make_unique<StatusMQ>(q.statusMQ);
        mInnerInput = std::make_unique<DataMQ>(q.inputDataMQ);
        mInnerOutput = std::make_unique<DataMQ>(q.outputDataMQ);
        return mInnerStatus->isValid() && mInnerInput->isValid() && mInnerOutput->isValid() &&
                EventFlag::createEventFlag(mInnerStatus->getEventFlagWord(), &mInnerFlag) == 0;
    }
    bool dataQueues(const Parameter::Common& c) {
        size_t size = c.input.frameCount * channels(c.input.base.channelMask);
        mInput = std::make_unique<DataMQ>(size);
        mOutput = std::make_unique<DataMQ>(size);
        mWork.resize(size); mStereo.resize(c.input.frameCount * 2);
        mCommon = c;
        mFault = false;
        return mInput->isValid() && mOutput->isValid();
    }
    void describe(OpenEffectReturn* out) {
        out->statusMQ = mStatus->dupeDesc();
        out->inputDataMQ = mInput->dupeDesc();
        out->outputDataMQ = mOutput->dupeDesc();
    }
    void run() {
        while (!mExit) {
            uint32_t flags = 0;
            mFlag->wait(kEventFlagDataMqNotEmpty, &flags, 100000000, true);
            if (mExit) break;
            std::lock_guard lock(mMutex);
            if (mState != State::PROCESSING || !mReady) continue;
            size_t count = mInput->availableToRead();
            if (!count) continue;
            const size_t channelCount = channels(mCommon.input.base.channelMask);
            const size_t stereoCount = count / channelCount * 2;
            bool good = !mFault && count <= mWork.size() && count % channelCount == 0 &&
                    mOutput->availableToWrite() >= count && mInput->read(mWork.data(), count);
            if (good) {
                if (channelCount == 4) malbec::audio::FoldQuadToStereo(mWork.data(), mStereo.data(), count / 4);
                const float* data = channelCount == 4 ? mStereo.data() : mWork.data();
                good = mInnerInput->write(data, stereoCount) &&
                        mInnerFlag->wake(kEventFlagDataMqNotEmpty) == 0;
            }
            IEffect::Status status{};
            good = good && mInnerStatus->readBlocking(&status, 1, 100000000) && status.status == 0 &&
                    status.fmqConsumed == static_cast<int>(stereoCount) &&
                    status.fmqProduced == static_cast<int>(count);
            good = good && mInnerOutput->read(mWork.data(), count) && mOutput->write(mWork.data(), count);
            if (!good && !mFault) {
                __android_log_print(ANDROID_LOG_ERROR, "MalbecDapBridge",
                        "PCM transport failed: requested=%zu consumed=%d produced=%d status=%d",
                        stereoCount, status.fmqConsumed, status.fmqProduced, status.status);
                mFault = true;
            }
            IEffect::Status reply{good ? STATUS_OK : STATUS_BAD_VALUE,
                    static_cast<int>(count), good ? static_cast<int>(count) : 0};
            mStatus->writeBlocking(&reply, 1, 100000000);
        }
    }
    std::shared_ptr<IEffect> mEngine;
    std::mutex mMutex;
    State mState = State::INIT;
    Parameter::Common mCommon;
    std::atomic<bool> mExit{false};
    bool mReady = false;
    bool mClosing = false;
    bool mFault = false;
    std::thread mWorker;
    EventFlag* mFlag = nullptr;
    EventFlag* mInnerFlag = nullptr;
    std::unique_ptr<StatusMQ> mStatus, mInnerStatus;
    std::unique_ptr<DataMQ> mInput, mOutput, mInnerInput, mInnerOutput;
    std::vector<float> mWork, mStereo;
};
}

extern "C" binder_exception_t createEffect(const AudioUuid* uuid, std::shared_ptr<IEffect>* out) {
    if (!uuid || !out || !library()) return EX_ILLEGAL_ARGUMENT;
    auto create = reinterpret_cast<Create>(dlsym(library(), "createEffect"));
    std::shared_ptr<IEffect> engine;
    if (!create || create(uuid, &engine) != EX_NONE || !engine) return EX_ILLEGAL_ARGUMENT;
    *out = ndk::SharedRefBase::make<Bridge>(std::move(engine));
    return EX_NONE;
}
extern "C" binder_exception_t queryEffect(const AudioUuid* uuid, Descriptor* out) {
    if (!uuid || !out || !library()) return EX_ILLEGAL_ARGUMENT;
    auto query = reinterpret_cast<Query>(dlsym(library(), "queryEffect"));
    return query ? query(uuid, out) : EX_ILLEGAL_ARGUMENT;
}
extern "C" binder_exception_t destroyEffect(const std::shared_ptr<IEffect>& effect) {
    if (!effect) return EX_ILLEGAL_ARGUMENT;
    effect->command(CommandId::STOP);
    return effect->close().isOk() ? EX_NONE : EX_ILLEGAL_STATE;
}
