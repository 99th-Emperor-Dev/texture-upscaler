#include <dlfcn.h>
typedef void (*Fn)(void);
typedef Fn (*Gipa)(void *, const char *);
static Gipa real;
static int used;

__attribute__((visibility("default"))) int vkshim_set(void *lib) {
    real = (Gipa)dlsym(lib, "vkGetInstanceProcAddr");
    return real != 0;
}
__attribute__((visibility("default"))) int vkshim_used(void) { return used; }
__attribute__((visibility("default"))) Fn vkGetInstanceProcAddr(void *instance, const char *name) {
    used = 1;
    return real ? real(instance, name) : 0;
}
