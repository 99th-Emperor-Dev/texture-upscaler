// The prebuilt ncnn/glslang libraries were compiled with a newer NDK whose C++ runtime exports
// this hash helper. NDK 26 only has it as an inline template. Weak, so a newer NDK's own wins.
#include <cstddef>
#include <functional>
#include <string>

_LIBCPP_BEGIN_NAMESPACE_STD
__attribute__((weak, visibility("hidden"))) size_t __hash_memory(const void *p, size_t n) noexcept {
    return __murmur2_or_cityhash<size_t>()(p, n);
}
_LIBCPP_END_NAMESPACE_STD
