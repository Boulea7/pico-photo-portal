#include "screen_camera.h"
#include "xr_common.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <limits>
#include <vector>

namespace portal::xr {
namespace {

// XR_PICO_camera_image revision 1, PICO Native SDK specification section 12.3.
// The Khronos Android loader headers do not declare this vendor extension.
// These ABI layouts correspond to PICO's public generated openxr.h (Khronos,
// Copyright 2017-2025, Apache-2.0 OR MIT), lines 12844-13143 at
// github.com/Pico-Developer/PICO-Unreal-Integration-SDK/commit/85ad9be50bc822eb789d967bd24a7326457b5010.
namespace pico {
XR_DEFINE_HANDLE(Device)
XR_DEFINE_HANDLE(Capture)
using Id = uint64_t;

enum class Type : int32_t {
    enumerateCameras = 1010033000, properties = 1010033002,
    facing = 1010033003, position = 1010033004, cameraType = 1010033005,
    getSupported = 1010033006, supported = 1010033007,
    supportedResolutions = 1010033008, resolution = 1010033009,
    transfer = 1010033011, format = 1010033013, model = 1010033015,
    createDevice = 1010033018, deviceCompletion = 1010033019,
    createCapture = 1010033020, captureCompletion = 1010033021,
    intrinsics = 1010033022, extrinsics = 1010033023, begin = 1010033024,
    acquire = 1010033025, image = 1010033026, rawBuffer = 1010033027,
    capabilities = 1010033028
};

struct Header { Type type; const void* next = nullptr; };
template<class T> struct Field { Header header; T value{}; };
struct List { Header header; uint32_t count; Header** items; };
struct CameraFilter { Header header; const List* properties; const List* capabilities; };
struct Resolutions { Header header; uint32_t capacity{}, count{}; XrExtent2Di* sizes{}; };
struct CaptureInfo { Header header; Device device; uint32_t count; const Header* const* items; };
template<class T> struct Completion { Header header; XrResult result{}; T handle{}; };
struct Intrinsics { Header header; XrVector2f focal{}, center{}, fov{}; };
struct Image { Header header; XrTime time{}; Id id{}; };
struct Buffer {
    Header header;
    uint32_t width{}, height{}, rowStride{}, bytesPerPixel{}, pixelStride{}, size{};
    uint8_t* pixels{};
};

constexpr int32_t worldFacing = 1, leftPosition = 2, colorPassthrough = 1;
constexpr int32_t rawTransfer = 1, rgba8888 = 1, pinhole = 1;
constexpr auto noUpdate = static_cast<XrResult>(1010033000);
constexpr auto unavailable = static_cast<XrResult>(-1010033000);
constexpr auto occupied = static_cast<XrResult>(-1010033001);

template<class... Args> using Function = XrResult (XRAPI_PTR *)(Args...);
struct Api {
    Function<XrInstance, const CameraFilter*, uint32_t, uint32_t*, Id*> enumerate{};
    Function<XrInstance, const Field<Id>*, List*> getSupported{};
    Function<XrInstance, const Field<Id>*, XrFutureEXT*> openDevice{};
    Function<XrInstance, XrFutureEXT, Completion<Device>*> finishDevice{};
    Function<Device> destroyDevice{};
    Function<XrSession, const CaptureInfo*, XrFutureEXT*> openCapture{};
    Function<XrSession, XrFutureEXT, Completion<Capture>*> finishCapture{};
    Function<Capture> destroyCapture{};
    Function<Capture, Intrinsics*> getIntrinsics{};
    Function<Capture, Field<XrPosef>*> getExtrinsics{};
    Function<Capture, Header*> begin{};
    Function<Capture> end{};
    Function<Capture, const Field<XrTime>*, Image*> acquire{};
    Function<Capture, Id, Header*> getData{};
    Function<Capture, Id> release{};
    PFN_xrPollFutureEXT poll{};
    PFN_xrCancelFutureEXT cancel{};

    bool load(XrInstance instance) {
        enumerate = resolve<decltype(enumerate)>(instance, "xrEnumerateAvailableCamerasPICO");
        getSupported = resolve<decltype(getSupported)>(instance, "xrGetCameraSupportedCapabilitiesPICO");
        openDevice = resolve<decltype(openDevice)>(instance, "xrCreateCameraDeviceAsyncPICO");
        finishDevice = resolve<decltype(finishDevice)>(instance, "xrCreateCameraDeviceCompletePICO");
        destroyDevice = resolve<decltype(destroyDevice)>(instance, "xrDestroyCameraDevicePICO");
        openCapture = resolve<decltype(openCapture)>(instance, "xrCreateCameraCaptureSessionAsyncPICO");
        finishCapture = resolve<decltype(finishCapture)>(instance, "xrCreateCameraCaptureSessionCompletePICO");
        destroyCapture = resolve<decltype(destroyCapture)>(instance, "xrDestroyCameraCaptureSessionPICO");
        getIntrinsics = resolve<decltype(getIntrinsics)>(instance, "xrGetCameraIntrinsicsPICO");
        getExtrinsics = resolve<decltype(getExtrinsics)>(instance, "xrGetCameraExtrinsicsPICO");
        begin = resolve<decltype(begin)>(instance, "xrBeginCameraCapturePICO");
        end = resolve<decltype(end)>(instance, "xrEndCameraCapturePICO");
        acquire = resolve<decltype(acquire)>(instance, "xrAcquireCameraImagePICO");
        getData = resolve<decltype(getData)>(instance, "xrGetCameraImageDataPICO");
        release = resolve<decltype(release)>(instance, "xrReleaseCameraImagePICO");
        poll = resolve<decltype(poll)>(instance, "xrPollFutureEXT");
        cancel = resolve<decltype(cancel)>(instance, "xrCancelFutureEXT");
        return enumerate && getSupported && openDevice && finishDevice && destroyDevice &&
            openCapture && finishCapture && destroyCapture && getIntrinsics && getExtrinsics &&
            begin && end && acquire && getData && release && poll && cancel;
    }
};
}  // namespace pico

using Clock = std::chrono::steady_clock;
constexpr auto captureTimeout = std::chrono::seconds(12);
constexpr auto sampleInterval = std::chrono::milliseconds(100);
constexpr uint64_t maxPixels = 16 * 1024 * 1024;

bool validPose(const XrPosef& pose) {
    const auto& p = pose.position;
    const auto& q = pose.orientation;
    const float norm = q.x*q.x + q.y*q.y + q.z*q.z + q.w*q.w;
    return std::isfinite(p.x) && std::isfinite(p.y) && std::isfinite(p.z) &&
           std::abs(norm - 1.f) < 0.02f;
}

bool validateLayout(pico::Buffer& buffer) {
    if (!buffer.pixels || !buffer.width || !buffer.height ||
        uint64_t(buffer.width) * buffer.height > maxPixels) return false;
    // Some CameraPack versions omit stride metadata for tightly packed RGBA.
    // Only infer a missing row stride when the allocation exactly fits that layout.
    if (buffer.bytesPerPixel && buffer.bytesPerPixel != 4) return false;
    if (!buffer.pixelStride) buffer.pixelStride = 4;
    if (buffer.pixelStride < 4) return false;
    const uint64_t row = uint64_t(buffer.width - 1) * buffer.pixelStride + 4;
    if (!buffer.rowStride && row * buffer.height == buffer.size)
        buffer.rowStride = static_cast<uint32_t>(row);
    return row <= buffer.rowStride &&
           uint64_t(buffer.height - 1) * buffer.rowStride + row <= buffer.size;
}

const char* errorText(XrResult error) {
    if (error == XR_ERROR_PERMISSION_INSUFFICIENT)
        return "相机权限未获准。请在头显设置中允许拾景使用相机。";
    if (error == pico::occupied) return "头显相机正在被占用，请稍后再试。";
    if (error == pico::unavailable || error == XR_ERROR_FEATURE_UNSUPPORTED)
        return "当前头显未提供可读取的左侧彩色相机。";
    return "头显相机未能完成取景，请重新对准手机再试。";
}

}  // namespace

struct ScreenCamera::State {
    enum class Phase { idle, request, device, capture, reading };
    Phase phase = Phase::idle;
    pico::Api api;
    bool available{}, capturing{}, receivedFrame{}, receivedPose{};
    XrInstance instance{};
    XrSession owner{};
    pico::Device device{};
    pico::Capture capture{};
    XrFutureEXT future{};
    pico::Intrinsics lens{{pico::Type::intrinsics}};
    pico::Field<XrPosef> extrinsic{{pico::Type::extrinsics}};
    XrExtent2Di size{};
    XrTime lastCapture{};
    Clock::time_point deadline{}, nextFrame{};

    void release() {
        if (future) {
            XrFutureCancelInfoEXT info{XR_TYPE_FUTURE_CANCEL_INFO_EXT};
            info.future = future;
            api.cancel(instance, &info);
        }
        if (capturing) api.end(capture);
        if (capture) api.destroyCapture(capture);
        if (device) api.destroyDevice(device);
        future = XR_NULL_FUTURE_EXT;
        capture = XR_NULL_HANDLE;
        device = XR_NULL_HANDLE;
        owner = XR_NULL_HANDLE;
        capturing = receivedFrame = receivedPose = false;
        lastCapture = 0;
        size = {};
        phase = Phase::idle;
    }

    XrResult selectCamera(pico::Id& camera) {
        using namespace pico;
        Field<int32_t> facing{{Type::facing}, worldFacing}, position{{Type::position}, leftPosition},
                       color{{Type::cameraType}, colorPassthrough};
        Header* properties[]{&facing.header, &position.header, &color.header};
        List propertyList{{Type::properties}, 3, properties};
        Field<int32_t> transfer{{Type::transfer}, rawTransfer}, format{{Type::format}, rgba8888},
                       model{{Type::model}, pinhole};
        Header* capabilities[]{&transfer.header, &format.header, &model.header};
        List capabilityList{{Type::capabilities}, 3, capabilities};
        CameraFilter filter{{Type::enumerateCameras}, &propertyList, &capabilityList};
        uint32_t count = 0;
        XrResult result = api.enumerate(instance, &filter, 0, &count, nullptr);
        if (result != XR_SUCCESS) return result;
        if (!count || count > 32) return unavailable;
        std::vector<Id> cameras(count);
        result = api.enumerate(instance, &filter, count, &count, cameras.data());
        if (result != XR_SUCCESS) return result;
        if (!count || count > cameras.size()) return unavailable;
        camera = cameras.front();
        return XR_SUCCESS;
    }

    XrResult selectResolution(pico::Id camera) {
        using namespace pico;
        Field<Id> info{{Type::getSupported}, camera};
        Resolutions sizes{{Type::supportedResolutions}};
        Header* item = &sizes.header;
        List query{{Type::supported}, 1, &item};
        XrResult result = api.getSupported(instance, &info, &query);
        if (result != XR_SUCCESS) return result;
        if (!sizes.count || sizes.count > 128) return XR_ERROR_FEATURE_UNSUPPORTED;
        std::vector<XrExtent2Di> offered(sizes.count);
        sizes.capacity = sizes.count;
        sizes.sizes = offered.data();
        result = api.getSupported(instance, &info, &query);
        if (result != XR_SUCCESS) return result;
        if (sizes.count > offered.size()) return XR_ERROR_SIZE_INSUFFICIENT;
        int bestDifference = std::numeric_limits<int>::max();
        for (uint32_t i = 0; i < sizes.count; ++i) {
            const auto& resolution = offered[i];
            if (resolution.width <= 0 || resolution.height <= 0 ||
                uint64_t(resolution.width) * resolution.height > maxPixels) continue;
            const int difference = std::abs(std::max(resolution.width, resolution.height) - 1536);
            if (difference < bestDifference) {
                size = resolution;
                bestDifference = difference;
            }
        }
        return size.width ? XR_SUCCESS : XR_ERROR_FEATURE_UNSUPPORTED;
    }

    XrResult open() {
        pico::Id id{};
        XrResult result = selectCamera(id);
        if (result != XR_SUCCESS) return result;
        result = selectResolution(id);
        if (result != XR_SUCCESS) return result;
        pico::Field<pico::Id> info{{pico::Type::createDevice}, id};
        result = api.openDevice(instance, &info, &future);
        if (result == XR_SUCCESS && !future) return XR_ERROR_RUNTIME_FAILURE;
        if (result == XR_SUCCESS) phase = Phase::device;
        return result;
    }

    XrResult finishOpeningDevice() {
        using namespace pico;
        Completion<Device> completion{{Type::deviceCompletion}};
        XrResult result = api.finishDevice(instance, future, &completion);
        if (XR_FAILED(result)) return result;
        future = XR_NULL_FUTURE_EXT;
        if (XR_FAILED(completion.result)) return completion.result;
        device = completion.handle;
        if (completion.result != XR_SUCCESS) return completion.result;
        if (result != XR_SUCCESS) return result;
        if (!device) return XR_ERROR_RUNTIME_FAILURE;

        Field<XrExtent2Di> resolution{{Type::resolution}, size};
        Field<int32_t> format{{Type::format}, rgba8888}, transfer{{Type::transfer}, rawTransfer},
                       model{{Type::model}, pinhole};
        const Header* settings[]{&resolution.header, &format.header, &transfer.header, &model.header};
        CaptureInfo info{{Type::createCapture}, device, 4, settings};
        result = api.openCapture(owner, &info, &future);
        if (result == XR_SUCCESS && !future) return XR_ERROR_RUNTIME_FAILURE;
        if (result == XR_SUCCESS) phase = Phase::capture;
        return result;
    }

    XrResult finishOpeningCapture() {
        using namespace pico;
        Completion<Capture> completion{{Type::captureCompletion}};
        XrResult result = api.finishCapture(owner, future, &completion);
        if (XR_FAILED(result)) return result;
        future = XR_NULL_FUTURE_EXT;
        if (XR_FAILED(completion.result)) return completion.result;
        capture = completion.handle;
        if (completion.result != XR_SUCCESS) return completion.result;
        if (result != XR_SUCCESS) return result;
        if (!capture) return XR_ERROR_RUNTIME_FAILURE;
        result = api.getIntrinsics(capture, &lens);
        if (result != XR_SUCCESS) return result;
        result = api.getExtrinsics(capture, &extrinsic);
        if (result != XR_SUCCESS) return result;
        if (!(lens.focal.x > 0 && lens.focal.y > 0) ||
            !std::isfinite(lens.focal.x) || !std::isfinite(lens.focal.y) ||
            !std::isfinite(lens.center.x) || !std::isfinite(lens.center.y) ||
            !validPose(extrinsic.value)) return XR_ERROR_RUNTIME_FAILURE;
        Header info{Type::begin};
        result = api.begin(capture, &info);
        if (result == XR_SUCCESS) {
            capturing = true;
            phase = Phase::reading;
            nextFrame = Clock::now();
            __android_log_print(ANDROID_LOG_INFO, logTag, "Left RGB camera capture started (%dx%d)",
                                size.width, size.height);
        }
        return result;
    }

    XrResult pollOpen() {
        XrFuturePollInfoEXT info{XR_TYPE_FUTURE_POLL_INFO_EXT};
        info.future = future;
        XrFuturePollResultEXT progress{XR_TYPE_FUTURE_POLL_RESULT_EXT};
        XrResult result = api.poll(instance, &info, &progress);
        if (result != XR_SUCCESS || progress.state == XR_FUTURE_STATE_PENDING_EXT) return result;
        if (progress.state != XR_FUTURE_STATE_READY_EXT) return XR_ERROR_RUNTIME_FAILURE;
        return phase == Phase::device ? finishOpeningDevice() : finishOpeningCapture();
    }

    XrResult read(XrSpace view, XrSpace world,
                  const std::function<bool(const ScreenCameraFrame&)>& consume, bool& accepted) {
        using namespace pico;
        const auto now = Clock::now();
        if (now < nextFrame) return XR_SUCCESS;
        nextFrame = now + sampleInterval;
        Field<XrTime> info{{Type::acquire}, lastCapture};
        Image image{{Type::image}};
        XrResult result = api.acquire(capture, &info, &image);
        if (result == noUpdate) return XR_SUCCESS;
        if (result != XR_SUCCESS) return result;

        // The synchronous consumer can allocate the cropped image. Always release
        // the runtime buffer, including a failed allocation or abandoned candidate.
        if (image.time > lastCapture) {
            try {
                result = consumeImage(image, view, world, consume, accepted);
            } catch (...) {
                result = XR_ERROR_RUNTIME_FAILURE;
            }
        }
        const XrResult released = api.release(capture, image.id);
        return result == XR_SUCCESS ? released : result;
    }

    XrResult consumeImage(const pico::Image& image, XrSpace view, XrSpace world,
                          const std::function<bool(const ScreenCameraFrame&)>& consume, bool& accepted) {
        using namespace pico;
        lastCapture = image.time;
        receivedFrame = true;
        XrSpaceLocation head{XR_TYPE_SPACE_LOCATION};
        XrResult result = xrLocateSpace(view, world, image.time, &head);
        if (result == XR_ERROR_TIME_INVALID) return XR_SUCCESS;
        if (result != XR_SUCCESS) return result;
        if ((head.locationFlags & validPoseBits) != validPoseBits || !validPose(head.pose)) return XR_SUCCESS;

        Buffer buffer{{Type::rawBuffer}};
        result = api.getData(capture, image.id, &buffer.header);
        if (result != XR_SUCCESS) return result;
        if (!validateLayout(buffer) || lens.center.x < 0 || lens.center.x >= buffer.width ||
            lens.center.y < 0 || lens.center.y >= buffer.height) return XR_ERROR_RUNTIME_FAILURE;
        if (!receivedPose)
            __android_log_print(ANDROID_LOG_INFO, logTag, "Left RGB frame with exposure-time pose: %ux%u, row=%u, pixel=%u",
                                buffer.width, buffer.height, buffer.rowStride, buffer.pixelStride);
        receivedPose = true;
        // PICO CameraPack uses the same local half-turn to convert the sensor's
        // optical axes to a view pose. Locate the head at exposure, not display time.
        XrPosef camera = compose(head.pose, extrinsic.value);
        camera.orientation = multiply(camera.orientation, {1, 0, 0, 0});
        // CameraPack projects +Y to increasing raw rows. Report top-origin
        // intrinsics while letting the cropper index the borrowed bottom-up rows.
        const XrVector2f opticalCenter{lens.center.x, float(buffer.height - 1) - lens.center.y};
        accepted = consume({buffer.pixels, buffer.size, buffer.width, buffer.height,
                            buffer.rowStride, buffer.pixelStride, image.time, lens.focal, opticalCenter, camera, true});
        return XR_SUCCESS;
    }
};

ScreenCamera::ScreenCamera() : state_(std::make_unique<State>()) {}
ScreenCamera::~ScreenCamera() { cancel(); }

void ScreenCamera::configure(XrInstance instance, bool cameraAndFutureEnabled) {
    cancel();
    state_->instance = instance;
    state_->available = instance && cameraAndFutureEnabled && state_->api.load(instance);
    __android_log_print(ANDROID_LOG_INFO, logTag, "Public PICO RGB camera API: extensions=%d functions=%d",
                        cameraAndFutureEnabled, state_->available);
}

void ScreenCamera::request() {
    if (active()) return;
    state_->deadline = Clock::now() + captureTimeout;
    state_->phase = State::Phase::request;
}

bool ScreenCamera::available() const { return state_->available; }
bool ScreenCamera::active() const { return state_->phase != State::Phase::idle; }
void ScreenCamera::cancel() { state_->release(); }

const char* ScreenCamera::update(XrSession session, XrSpace view, XrSpace world, bool cameraGranted,
                                 bool focused, const std::function<bool(const ScreenCameraFrame&)>& consume) {
    if (!active()) return nullptr;
    const char* error = nullptr;
    bool accepted = false;
    if (!state_->available) error = "当前头显运行时未提供公开的彩色相机接口。";
    else if (!cameraGranted) error = errorText(XR_ERROR_PERMISSION_INSUFFICIENT);
    else if (!focused || !session || !world || !view || (state_->owner && state_->owner != session))
        error = "已停止相机取景，请回到展厅后重新抓取。";
    else if (!consume) error = "当前没有可用的屏幕识别器。";
    else if (Clock::now() >= state_->deadline) {
        if (!state_->receivedFrame) error = "头显相机暂时没有返回新画面，请重试。";
        else if (!state_->receivedPose) error = "取景时头部定位未就绪，请保持追踪后重试。";
        else error = "未识别到手机屏幕。请让屏幕四角完整可见，再次抓取。";
    } else {
        state_->owner = session;
        XrResult result;
        const auto phase = state_->phase;
        if (phase == State::Phase::request) result = state_->open();
        else if (phase == State::Phase::reading) result = state_->read(view, world, consume, accepted);
        else result = state_->pollOpen();
        if (result != XR_SUCCESS) {
            __android_log_print(ANDROID_LOG_WARN, logTag, "Left RGB capture phase %d returned %d",
                                static_cast<int>(phase), result);
            error = errorText(result);
        }
    }
    if (error || accepted) cancel();
    return error;
}

}  // namespace portal::xr
