// Proxify - Windows 10 (build 20348+) / Windows 11 WASAPI Process Loopback Capture Helper
// Captures audio exclusively from a target process tree (default: Spotify.exe)
// and streams 48 kHz, 16-bit signed mono PCM in 20 ms frames (960 samples = 1920 bytes) to stdout.

#ifndef UNICODE
#define UNICODE
#endif
#ifndef _UNICODE
#define _UNICODE
#endif
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif

#include <windows.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <audiopolicy.h>
#include <tlhelp32.h>
#include <avrt.h>
#include <io.h>
#include <fcntl.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#if defined(__has_include) && __has_include(<audioclientactivationparams.h>)
#include <audioclientactivationparams.h>
#else
#ifndef VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK
#define VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK L"VAD\\Process_Loopback"
#endif

typedef enum AUDIOCLIENT_ACTIVATION_TYPE {
    AUDIOCLIENT_ACTIVATION_TYPE_DEFAULT = 0,
    AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK = 1
} AUDIOCLIENT_ACTIVATION_TYPE;

typedef enum PROCESS_LOOPBACK_MODE {
    PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE = 0,
    PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE = 1
} PROCESS_LOOPBACK_MODE;

typedef struct AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS {
    DWORD TargetProcessId;
    PROCESS_LOOPBACK_MODE ProcessLoopbackMode;
} AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS;

typedef struct AUDIOCLIENT_ACTIVATION_PARAMS {
    AUDIOCLIENT_ACTIVATION_TYPE ActivationType;
    union {
        AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS ProcessLoopbackParams;
    };
} AUDIOCLIENT_ACTIVATION_PARAMS;
#endif

#ifndef AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM
#define AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM 0x80000000
#endif
#ifndef AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY
#define AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY 0x08000000
#endif

// Standard COM GUIDs defined locally to avoid MinGW linker/header discrepancies
static const IID LOCAL_IID_IAgileObject = {
    0x94ea2b94, 0xe9cc, 0x49e0, {0xc0, 0xff, 0xee, 0x64, 0xca, 0x8f, 0x5b, 0x90}
};
static const IID LOCAL_IID_IAudioClient = {
    0x1cb9ad4c, 0xdbfa, 0x4c32, {0xb1, 0x78, 0xc2, 0xf5, 0x68, 0xa7, 0x03, 0xb2}
};
static const IID LOCAL_IID_IAudioCaptureClient = {
    0xc8adbd64, 0xe71e, 0x48a0, {0xa4, 0xde, 0x18, 0x5c, 0x39, 0x5c, 0xd3, 0x17}
};
static const IID LOCAL_IID_IActivateAudioInterfaceCompletionHandler = {
    0x41d949ab, 0x9862, 0x444a, {0x80, 0xf6, 0xc2, 0x61, 0x33, 0x4d, 0xa5, 0xeb}
};
static const CLSID LOCAL_CLSID_MMDeviceEnumerator = {
    0xbcde0395, 0xe52f, 0x467c, {0x8e, 0x3d, 0xc4, 0x57, 0x92, 0x91, 0x69, 0x2e}
};
static const IID LOCAL_IID_IMMDeviceEnumerator = {
    0xa95664d2, 0x9614, 0x4f35, {0xa7, 0x46, 0xde, 0x8d, 0xb6, 0x36, 0x17, 0xe6}
};
static const IID LOCAL_IID_IAudioSessionManager2 = {
    0x77aa99a0, 0x1bd6, 0x484f, {0x8b, 0xc7, 0x2c, 0x65, 0x4c, 0x9a, 0x9b, 0x6f}
};
static const IID LOCAL_IID_IAudioSessionControl2 = {
    0xbfb7ff88, 0x7239, 0x4fc9, {0x8f, 0xa2, 0x07, 0xc9, 0x50, 0xbe, 0x9c, 0x6d}
};

typedef HRESULT(WINAPI* PFN_ActivateAudioInterfaceAsync)(
    LPCWSTR deviceInterfacePath,
    REFIID riid,
    PROPVARIANT* activationParams,
    IActivateAudioInterfaceCompletionHandler* completionHandler,
    IActivateAudioInterfaceAsyncOperation** activationOperation
);

static std::atomic<bool> g_running{true};
static HANDLE g_stopEvent = nullptr;

static constexpr uint32_t TARGET_SAMPLE_RATE = 48000;
static constexpr size_t FRAME_SAMPLES = 960; // 20 ms at 48 kHz mono

static void logStatus(const char* msg) {
    std::fprintf(stderr, "%s\n", msg);
    std::fflush(stderr);
}

static std::wstring toLowerW(const std::wstring& s) {
    std::wstring out = s;
    std::transform(out.begin(), out.end(), out.begin(), [](wchar_t c) {
        return (c >= L'A' && c <= L'Z') ? static_cast<wchar_t>(c - L'A' + L'a') : c;
    });
    return out;
}

static std::wstring utf8ToWide(const std::string& str) {
    if (str.empty()) return L"";
    int needed = MultiByteToWideChar(CP_UTF8, 0, str.data(), static_cast<int>(str.size()), nullptr, 0);
    if (needed <= 0) return L"";
    std::wstring out(needed, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, str.data(), static_cast<int>(str.size()), out.data(), needed);
    return out;
}

// Query Windows Audio Session Manager for any active/inactive render session belonging to a matching PID.
static DWORD findPidFromAudioSessions(
    const std::unordered_set<DWORD>& matchPids,
    const std::unordered_map<DWORD, DWORD>& parentMap
) {
    IMMDeviceEnumerator* enumerator = nullptr;
    HRESULT hr = CoCreateInstance(
        LOCAL_CLSID_MMDeviceEnumerator,
        nullptr,
        CLSCTX_ALL,
        LOCAL_IID_IMMDeviceEnumerator,
        reinterpret_cast<void**>(&enumerator)
    );
    if (FAILED(hr) || !enumerator) {
        return 0;
    }

    IMMDevice* device = nullptr;
    hr = enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device);
    enumerator->Release();
    if (FAILED(hr) || !device) {
        return 0;
    }

    IAudioSessionManager2* sessionManager = nullptr;
    hr = device->Activate(LOCAL_IID_IAudioSessionManager2, CLSCTX_ALL, nullptr, reinterpret_cast<void**>(&sessionManager));
    device->Release();
    if (FAILED(hr) || !sessionManager) {
        return 0;
    }

    IAudioSessionEnumerator* sessionEnum = nullptr;
    hr = sessionManager->GetSessionEnumerator(&sessionEnum);
    sessionManager->Release();
    if (FAILED(hr) || !sessionEnum) {
        return 0;
    }

    int count = 0;
    sessionEnum->GetCount(&count);

    DWORD bestActivePid = 0;
    DWORD bestInactivePid = 0;

    for (int i = 0; i < count; ++i) {
        IAudioSessionControl* ctrl = nullptr;
        if (FAILED(sessionEnum->GetSession(i, &ctrl)) || !ctrl) {
            continue;
        }

        AudioSessionState sessionState = AudioSessionStateInactive;
        ctrl->GetState(&sessionState);

        IAudioSessionControl2* ctrl2 = nullptr;
        if (SUCCEEDED(ctrl->QueryInterface(LOCAL_IID_IAudioSessionControl2, reinterpret_cast<void**>(&ctrl2))) && ctrl2) {
            DWORD spid = 0;
            if (SUCCEEDED(ctrl2->GetProcessId(&spid)) && spid != 0) {
                // Walk up ancestors if needed to see if this audio session belongs to our target process tree
                DWORD cur = spid;
                DWORD matchedAncestor = 0;
                for (int depth = 0; depth < 12 && cur != 0; ++depth) {
                    if (matchPids.find(cur) != matchPids.end()) {
                        matchedAncestor = cur;
                    }
                    auto it = parentMap.find(cur);
                    if (it == parentMap.end() || it->second == cur) break;
                    cur = it->second;
                }

                if (matchedAncestor != 0) {
                    if (sessionState == AudioSessionStateActive) {
                        bestActivePid = matchedAncestor;
                    } else if (bestInactivePid == 0) {
                        bestInactivePid = matchedAncestor;
                    }
                }
            }
            ctrl2->Release();
        }
        ctrl->Release();

        if (bestActivePid != 0) {
            break;
        }
    }

    sessionEnum->Release();
    return bestActivePid != 0 ? bestActivePid : bestInactivePid;
}

static DWORD findBestTargetProcessId(const std::wstring& targetExeLower) {
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snap == INVALID_HANDLE_VALUE) {
        return 0;
    }

    struct ProcEntry {
        DWORD pid;
        DWORD ppid;
    };

    std::vector<ProcEntry> matches;
    std::unordered_set<DWORD> matchPids;
    std::unordered_map<DWORD, DWORD> parentMap;

    PROCESSENTRY32W pe{};
    pe.dwSize = sizeof(pe);
    if (Process32FirstW(snap, &pe)) {
        do {
            parentMap[pe.th32ProcessID] = pe.th32ParentProcessID;
            std::wstring exeName = toLowerW(pe.szExeFile);
            if (exeName == targetExeLower) {
                matches.push_back({pe.th32ProcessID, pe.th32ParentProcessID});
                matchPids.insert(pe.th32ProcessID);
            }
        } while (Process32NextW(snap, &pe));
    }
    CloseHandle(snap);

    if (matches.empty()) {
        return 0;
    }

    // 1. Prefer the target root process that actually owns an active Windows audio session.
    DWORD sessionRootPid = findPidFromAudioSessions(matchPids, parentMap);
    if (sessionRootPid != 0) {
        return sessionRootPid;
    }

    // 2. Otherwise pick the root process with the largest matching process tree
    //    (e.g., main Spotify Electron/Chromium browser process rather than an orphaned helper).
    std::unordered_map<DWORD, int> rootChildCounts;
    for (const auto& m : matches) {
        DWORD cur = m.pid;
        DWORD root = m.pid;
        for (int depth = 0; depth < 12; ++depth) {
            auto it = parentMap.find(cur);
            if (it == parentMap.end() || matchPids.find(it->second) == matchPids.end() || it->second == cur) {
                root = cur;
                break;
            }
            cur = it->second;
            root = cur;
        }
        rootChildCounts[root]++;
    }

    DWORD bestRoot = matches.front().pid;
    int bestCount = -1;
    for (const auto& kv : rootChildCounts) {
        if (kv.second > bestCount) {
            bestCount = kv.second;
            bestRoot = kv.first;
        }
    }
    return bestRoot;
}

static bool isProcessAlive(DWORD pid) {
    HANDLE proc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!proc) {
        return false;
    }
    DWORD exitCode = 0;
    bool alive = GetExitCodeProcess(proc, &exitCode) && exitCode == STILL_ACTIVE;
    CloseHandle(proc);
    return alive;
}

class ActivationCompletionHandler final : public IActivateAudioInterfaceCompletionHandler {
public:
    ActivationCompletionHandler() : refCount_(1), resultHr_(E_FAIL), audioClient_(nullptr) {
        doneEvent_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    }

    ~ActivationCompletionHandler() {
        if (audioClient_) audioClient_->Release();
        if (doneEvent_) CloseHandle(doneEvent_);
    }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown ||
            riid == LOCAL_IID_IActivateAudioInterfaceCompletionHandler ||
            riid == LOCAL_IID_IAgileObject) {
            *ppv = static_cast<IActivateAudioInterfaceCompletionHandler*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override {
        return static_cast<ULONG>(InterlockedIncrement(&refCount_));
    }

    ULONG STDMETHODCALLTYPE Release() override {
        ULONG count = static_cast<ULONG>(InterlockedDecrement(&refCount_));
        if (count == 0) {
            delete this;
        }
        return count;
    }

    HRESULT STDMETHODCALLTYPE ActivateCompleted(IActivateAudioInterfaceAsyncOperation* operation) override {
        HRESULT activateHr = E_FAIL;
        IUnknown* unk = nullptr;
        HRESULT hr = operation->GetActivateResult(&activateHr, &unk);
        if (SUCCEEDED(hr) && SUCCEEDED(activateHr) && unk) {
            hr = unk->QueryInterface(LOCAL_IID_IAudioClient, reinterpret_cast<void**>(&audioClient_));
            unk->Release();
            resultHr_ = hr;
        } else {
            resultHr_ = FAILED(hr) ? hr : activateHr;
        }
        SetEvent(doneEvent_);
        return S_OK;
    }

    HRESULT waitAndGetClient(IAudioClient** outClient) {
        WaitForSingleObject(doneEvent_, INFINITE);
        if (SUCCEEDED(resultHr_) && audioClient_) {
            *outClient = audioClient_;
            audioClient_->AddRef();
        }
        return resultHr_;
    }

private:
    LONG refCount_;
    HANDLE doneEvent_;
    HRESULT resultHr_;
    IAudioClient* audioClient_;
};

static bool writeAllStdout(const void* data, size_t bytes) {
    const uint8_t* ptr = static_cast<const uint8_t*>(data);
    size_t remaining = bytes;
    int fd = _fileno(stdout);
    while (remaining > 0) {
        int written = _write(fd, ptr, static_cast<unsigned int>(remaining));
        if (written <= 0) {
            return false;
        }
        ptr += written;
        remaining -= static_cast<size_t>(written);
    }
    return true;
}

static bool isFrameSilent(const int16_t* samples, size_t count) {
    for (size_t i = 0; i < count; ++i) {
        if (samples[i] > 2 || samples[i] < -2) {
            return false;
        }
    }
    return true;
}

static void stdinWatchdog() {
    char buf[64];
    while (g_running.load()) {
        int n = _read(_fileno(stdin), buf, sizeof(buf));
        if (n <= 0) {
            g_running.store(false);
            if (g_stopEvent) SetEvent(g_stopEvent);
            break;
        }
        for (int i = 0; i < n; ++i) {
            if (buf[i] == 'q' || buf[i] == 'Q') {
                g_running.store(false);
                if (g_stopEvent) SetEvent(g_stopEvent);
                return;
            }
        }
    }
}

static HRESULT initializeCaptureFormat(IAudioClient* audioClient, WAVEFORMATEX& outWfx) {
    const struct Attempt {
        WORD channels;
        DWORD flags;
    } attempts[] = {
        { 1, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK },
        { 2, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK },
        { 1, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY },
        { 2, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY }
    };

    HRESULT lastHr = E_FAIL;
    for (const auto& a : attempts) {
        WAVEFORMATEX wfx{};
        wfx.wFormatTag = WAVE_FORMAT_PCM;
        wfx.nChannels = a.channels;
        wfx.nSamplesPerSec = TARGET_SAMPLE_RATE;
        wfx.wBitsPerSample = 16;
        wfx.nBlockAlign = wfx.nChannels * (wfx.wBitsPerSample / 8);
        wfx.nAvgBytesPerSec = wfx.nSamplesPerSec * wfx.nBlockAlign;
        wfx.cbSize = 0;

        lastHr = audioClient->Initialize(AUDCLNT_SHAREMODE_SHARED, a.flags, 0, 0, &wfx, nullptr);
        if (SUCCEEDED(lastHr)) {
            outWfx = wfx;
            return S_OK;
        }
    }
    return lastHr;
}

static int captureProcessLoop(
    PFN_ActivateAudioInterfaceAsync pActivateAudioInterfaceAsync,
    DWORD pid,
    const std::wstring& targetExeLower,
    const std::string& targetNameUtf8,
    bool testMode,
    int testSeconds
) {
    AUDIOCLIENT_ACTIVATION_PARAMS activationParams{};
    activationParams.ActivationType = AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK;
    activationParams.ProcessLoopbackParams.TargetProcessId = pid;
    activationParams.ProcessLoopbackParams.ProcessLoopbackMode =
        PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE;

    PROPVARIANT propVar{};
    propVar.vt = VT_BLOB;
    propVar.blob.cbSize = sizeof(activationParams);
    propVar.blob.pBlobData = reinterpret_cast<BYTE*>(&activationParams);

    ActivationCompletionHandler* handler = new ActivationCompletionHandler();
    IActivateAudioInterfaceAsyncOperation* asyncOp = nullptr;

    HRESULT hr = pActivateAudioInterfaceAsync(
        VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK,
        LOCAL_IID_IAudioClient,
        &propVar,
        handler,
        &asyncOp
    );

    if (FAILED(hr)) {
        handler->Release();
        char errBuf[128];
        std::snprintf(errBuf, sizeof(errBuf), "STATUS:ERROR:ActivateAudioInterfaceAsync failed (0x%08lX)", static_cast<unsigned long>(hr));
        logStatus(errBuf);
        return -1;
    }

    IAudioClient* audioClient = nullptr;
    hr = handler->waitAndGetClient(&audioClient);
    if (asyncOp) asyncOp->Release();
    handler->Release();

    if (FAILED(hr) || !audioClient) {
        char errBuf[128];
        std::snprintf(errBuf, sizeof(errBuf), "STATUS:ERROR:WASAPI Process Loopback activation failed (0x%08lX)", static_cast<unsigned long>(hr));
        logStatus(errBuf);
        return -1;
    }

    WAVEFORMATEX wfx{};
    hr = initializeCaptureFormat(audioClient, wfx);
    if (FAILED(hr)) {
        audioClient->Release();
        char errBuf[128];
        std::snprintf(errBuf, sizeof(errBuf), "STATUS:ERROR:IAudioClient::Initialize failed (0x%08lX)", static_cast<unsigned long>(hr));
        logStatus(errBuf);
        return -1;
    }

    HANDLE sampleReadyEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    hr = audioClient->SetEventHandle(sampleReadyEvent);
    if (FAILED(hr)) {
        CloseHandle(sampleReadyEvent);
        audioClient->Release();
        logStatus("STATUS:ERROR:SetEventHandle failed");
        return -1;
    }

    IAudioCaptureClient* captureClient = nullptr;
    hr = audioClient->GetService(LOCAL_IID_IAudioCaptureClient, reinterpret_cast<void**>(&captureClient));
    if (FAILED(hr) || !captureClient) {
        CloseHandle(sampleReadyEvent);
        audioClient->Release();
        logStatus("STATUS:ERROR:GetService(IAudioCaptureClient) failed");
        return -1;
    }

    hr = audioClient->Start();
    if (FAILED(hr)) {
        captureClient->Release();
        CloseHandle(sampleReadyEvent);
        audioClient->Release();
        logStatus("STATUS:ERROR:IAudioClient::Start failed");
        return -1;
    }

    DWORD mmcssTaskIdx = 0;
    HANDLE mmcssHandle = AvSetMmThreadCharacteristicsW(L"Audio", &mmcssTaskIdx);

    {
        char statusBuf[256];
        std::snprintf(statusBuf, sizeof(statusBuf), "STATUS:CAPTURING:%lu:%s:%u",
            static_cast<unsigned long>(pid), targetNameUtf8.c_str(), static_cast<unsigned>(wfx.nChannels));
        logStatus(statusBuf);
    }

    std::vector<int16_t> sampleQueue;
    sampleQueue.reserve(FRAME_SAMPLES * 4);

    HANDLE waitHandles[2] = { sampleReadyEvent, g_stopEvent };
    ULONGLONG lastAliveCheck = GetTickCount64();
    ULONGLONG lastSessionRecheck = GetTickCount64();
    ULONGLONG startTick = GetTickCount64();
    int consecutiveSilentFrames = 0;
    uint64_t testFramesCaptured = 0;
    uint64_t testNonSilentFrames = 0;
    int testPeak = 0;

    int exitReason = 0; // 0 = stop requested, 1 = process exited or better PID found (reconnect)

    while (g_running.load()) {
        DWORD waitResult = WaitForMultipleObjects(2, waitHandles, FALSE, 250);
        if (waitResult == WAIT_OBJECT_0 + 1) {
            exitReason = 0;
            break;
        }

        if (testMode && (GetTickCount64() - startTick) >= static_cast<ULONGLONG>(testSeconds) * 1000ULL) {
            exitReason = 0;
            break;
        }

        UINT32 packetLength = 0;
        hr = captureClient->GetNextPacketSize(&packetLength);
        if (FAILED(hr)) {
            exitReason = 1;
            break;
        }

        while (packetLength > 0 && g_running.load()) {
            BYTE* data = nullptr;
            UINT32 numFrames = 0;
            DWORD flags = 0;
            hr = captureClient->GetBuffer(&data, &numFrames, &flags, nullptr, nullptr);
            if (FAILED(hr)) {
                exitReason = 1;
                break;
            }

            bool silentPacket = (flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0 || data == nullptr;
            if (!silentPacket && numFrames > 0) {
                const int16_t* pcm = reinterpret_cast<const int16_t*>(data);
                if (wfx.nChannels == 1) {
                    sampleQueue.insert(sampleQueue.end(), pcm, pcm + numFrames);
                } else {
                    for (UINT32 i = 0; i < numFrames; ++i) {
                        int32_t mixed = (static_cast<int32_t>(pcm[i * 2]) + static_cast<int32_t>(pcm[i * 2 + 1])) / 2;
                        sampleQueue.push_back(static_cast<int16_t>(mixed));
                    }
                }
            } else if (numFrames > 0 && !sampleQueue.empty()) {
                sampleQueue.insert(sampleQueue.end(), numFrames, 0);
            }

            captureClient->ReleaseBuffer(numFrames);

            while (sampleQueue.size() >= FRAME_SAMPLES) {
                bool silent = isFrameSilent(sampleQueue.data(), FRAME_SAMPLES);
                if (silent) {
                    consecutiveSilentFrames++;
                } else {
                    consecutiveSilentFrames = 0;
                }

                if (testMode) {
                    testFramesCaptured++;
                    if (!silent) {
                        testNonSilentFrames++;
                        for (size_t i = 0; i < FRAME_SAMPLES; ++i) {
                            int v = std::abs(static_cast<int>(sampleQueue[i]));
                            if (v > testPeak) testPeak = v;
                        }
                    }
                } else {
                    // Emit up to 8 trailing silent frames (160 ms) when pausing to avoid clicks,
                    // then stop emitting so Simple Voice Chat stays quiet when Spotify is paused.
                    if (consecutiveSilentFrames <= 8) {
                        if (!writeAllStdout(sampleQueue.data(), FRAME_SAMPLES * sizeof(int16_t))) {
                            g_running.store(false);
                            exitReason = 0;
                            break;
                        }
                    }
                }

                sampleQueue.erase(sampleQueue.begin(), sampleQueue.begin() + FRAME_SAMPLES);
            }

            if (FAILED(captureClient->GetNextPacketSize(&packetLength))) {
                exitReason = 1;
                break;
            }
        }

        if (exitReason == 1) break;

        ULONGLONG now = GetTickCount64();
        if (now - lastAliveCheck >= 1000) {
            lastAliveCheck = now;
            if (!isProcessAlive(pid)) {
                logStatus("STATUS:RECONNECTING");
                exitReason = 1;
                break;
            }
        }

        // If we have been hearing pure silence for >3s, check if another instance of targetExe
        // now owns the active Windows audio session (e.g. Spotify relaunched/updated in place).
        if (!testMode && consecutiveSilentFrames > 150 && (now - lastSessionRecheck >= 3000)) {
            lastSessionRecheck = now;
            DWORD betterPid = findBestTargetProcessId(targetExeLower);
            if (betterPid != 0 && betterPid != pid) {
                logStatus("STATUS:RECONNECTING");
                exitReason = 1;
                break;
            }
        }
    }

    if (testMode) {
        char summary[256];
        std::snprintf(summary, sizeof(summary),
            "TEST_RESULT:frames=%llu,non_silent=%llu,peak=%d",
            static_cast<unsigned long long>(testFramesCaptured),
            static_cast<unsigned long long>(testNonSilentFrames),
            testPeak);
        logStatus(summary);
    }

    if (mmcssHandle) AvRevertMmThreadCharacteristics(mmcssHandle);
    audioClient->Stop();
    captureClient->Release();
    CloseHandle(sampleReadyEvent);
    audioClient->Release();

    return exitReason;
}

int main(int argc, char** argv) {
    std::string targetProcess = "Spotify.exe";
    bool testMode = false;
    int testSeconds = 2;

    for (int i = 1; i < argc; ++i) {
        if (std::strcmp(argv[i], "--process") == 0 && i + 1 < argc) {
            targetProcess = argv[++i];
        } else if (std::strcmp(argv[i], "--test-seconds") == 0 && i + 1 < argc) {
            testMode = true;
            testSeconds = std::max(1, std::atoi(argv[++i]));
        }
    }

    std::wstring targetWide = utf8ToWide(targetProcess);
    std::wstring targetLower = toLowerW(targetWide);
    if (targetLower.size() < 4 || targetLower.substr(targetLower.size() - 4) != L".exe") {
        targetWide += L".exe";
        targetLower += L".exe";
        targetProcess += ".exe";
    }

    _setmode(_fileno(stdout), _O_BINARY);

    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (FAILED(hr)) {
        logStatus("STATUS:ERROR:CoInitializeEx failed");
        return 1;
    }

    HMODULE mmdevapi = LoadLibraryW(L"mmdevapi.dll");
    if (!mmdevapi) {
        logStatus("STATUS:ERROR:Failed to load mmdevapi.dll");
        CoUninitialize();
        return 1;
    }

    auto pActivateAudioInterfaceAsync = reinterpret_cast<PFN_ActivateAudioInterfaceAsync>(
        GetProcAddress(mmdevapi, "ActivateAudioInterfaceAsync")
    );
    if (!pActivateAudioInterfaceAsync) {
        logStatus("STATUS:ERROR:ActivateAudioInterfaceAsync not supported on this Windows version");
        FreeLibrary(mmdevapi);
        CoUninitialize();
        return 1;
    }

    g_stopEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr);

    std::thread watchdog;
    if (!testMode) {
        watchdog = std::thread(stdinWatchdog);
        watchdog.detach();
    }

    bool waitingLogged = false;
    while (g_running.load()) {
        DWORD pid = findBestTargetProcessId(targetLower);
        if (pid == 0) {
            if (!waitingLogged) {
                char buf[256];
                std::snprintf(buf, sizeof(buf), "STATUS:WAITING:%s", targetProcess.c_str());
                logStatus(buf);
                waitingLogged = true;
            }
            if (testMode) {
                break;
            }
            if (WaitForSingleObject(g_stopEvent, 1000) == WAIT_OBJECT_0) {
                break;
            }
            continue;
        }

        waitingLogged = false;
        int res = captureProcessLoop(pActivateAudioInterfaceAsync, pid, targetLower, targetProcess, testMode, testSeconds);
        if (testMode || res == 0) {
            break;
        }
        if (WaitForSingleObject(g_stopEvent, 1000) == WAIT_OBJECT_0) {
            break;
        }
    }

    CloseHandle(g_stopEvent);
    FreeLibrary(mmdevapi);
    CoUninitialize();
    return 0;
}
