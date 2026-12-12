LOCAL_PATH := $(call my-dir)

# ndk-build defaults to APP_STL=none, but the RIFE module links a prebuilt ncnn
# that needs the C++ runtime. AGP's ndkBuild DSL cannot pass `arguments`, so this
# is a best-effort assignment; the j2merife module also links libc++ explicitly.
APP_STL := c++_static

include $(CLEAR_VARS)

LOCAL_CFLAGS    := -O3 -DM3G_TARGET_ANDROID -DM3G_GL_ES_1_1 #-DM3G_DEBUG
LOCAL_CXXFLAGS  := $(LOCAL_CFLAGS)
LOCAL_LDLIBS    := -llog -lEGL -lGLESv1_CM -lz -ljnigraphics
LOCAL_MODULE    := javam3g
LOCAL_C_INCLUDES := $(LOCAL_PATH)/m3g/inc/
LOCAL_SRC_FILES := \
	m3g/CSynchronization.cpp \
	m3g/m3g_android_java_api.cpp \
	m3g/src/m3g_core.c \
	m3g/src/m3g_android.cpp \
	m3g/src/m3g_android_gl.cpp

# Don't strip debug builds
ifeq ($(NDK_DEBUG),1)
    cmd-strip :=
endif

ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
    LOCAL_ARM_NEON := false
endif

include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE    := micro3d
LOCAL_SRC_FILES := \
	micro3d/src/utils.cpp  \

LOCAL_CPPFLAGS +=
LOCAL_LDLIBS := -llog -lGLESv2 -ljnigraphics
LOCAL_STATIC_LIBRARIES :=
LOCAL_C_INCLUDES := $(LOCAL_PATH)/micro3d/inc

# Don't strip debug builds
ifeq ($(NDK_DEBUG),1)
    cmd-strip :=
endif

ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
    LOCAL_ARM_NEON := false
endif

include $(BUILD_SHARED_LIBRARY)

# RIFE frame generation (optional).
#
# Requires a prebuilt ncnn for every ABI that is built, extracted to
# src/main/cpp/ncnn/<abi>/{include/ncnn,lib/libncnn.a}, e.g. from the
# ncnn-<date>-android.zip release asset. When the library is missing for the
# current ABI the module is simply skipped and the emulator falls back to
# rendering without frame generation.
NCNN_ROOT := $(LOCAL_PATH)/ncnn
NCNN_LIB := $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/lib/libncnn.a

ifneq ($(wildcard $(NCNN_LIB)),)
# ndk-build defaults to APP_STL=none and AGP's ndkBuild DSL has no `arguments`,
# so libc++ is linked explicitly below. Paths are resolved with $(wildcard) and
# only added when they exist, so a missing STL never breaks the link outright.
ifeq ($(TARGET_ARCH_ABI),arm64-v8a)
    NDK_TRIPLE := aarch64-linux-android
else ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
    NDK_TRIPLE := arm-linux-androideabi
else ifeq ($(TARGET_ARCH_ABI),x86)
    NDK_TRIPLE := i686-linux-android
else ifeq ($(TARGET_ARCH_ABI),x86_64)
    NDK_TRIPLE := x86_64-linux-android
endif

NDK_STL_DIR := $(if $(NDK_TRIPLE),$(firstword $(foreach d,$(NDK_ROOT) $(NDK_HOME) $(ANDROID_NDK_HOME) /usr/local/lib/android/sdk/ndk/22.1.7171670,$(wildcard $(d)/toolchains/llvm/prebuilt/*/sysroot/usr/lib/$(NDK_TRIPLE)))))

RIFE_STL_LIBS :=
ifneq ($(NDK_STL_DIR),)
RIFE_STL_LIBS := $(firstword $(wildcard $(NDK_STL_DIR)/libc++_static.a $(NDK_STL_DIR)/*/libc++_static.a)) \
                 $(firstword $(wildcard $(NDK_STL_DIR)/libc++abi.a $(NDK_STL_DIR)/*/libc++abi.a)) \
                 $(firstword $(wildcard $(NDK_STL_DIR)/libunwind.a $(NDK_STL_DIR)/*/libunwind.a))
endif

$(info [rife] NDK_STL_DIR=$(NDK_STL_DIR))
$(info [rife] RIFE_STL_LIBS=$(RIFE_STL_LIBS))

include $(CLEAR_VARS)
LOCAL_MODULE    := ncnn
LOCAL_SRC_FILES := ncnn/$(TARGET_ARCH_ABI)/lib/libncnn.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE    := j2merife
LOCAL_SRC_FILES := \
	rife/rife_jni.cpp \
	rife/warp.cpp
LOCAL_C_INCLUDES := $(LOCAL_PATH)/rife $(NCNN_ROOT)/$(TARGET_ARCH_ABI)/include/ncnn
LOCAL_CXXFLAGS   := -O3 -std=c++14 -fopenmp
LOCAL_LDFLAGS    := -fopenmp
# -landroid: the prebuilt ncnn references AAsset* (model loading from assets)
# $(RIFE_STL_LIBS): libc++ runtime, required by both ncnn and this module
LOCAL_LDLIBS     := -llog -landroid $(RIFE_STL_LIBS)
LOCAL_STATIC_LIBRARIES := ncnn

# Don't strip debug builds
ifeq ($(NDK_DEBUG),1)
    cmd-strip :=
endif

include $(BUILD_SHARED_LIBRARY)
endif
