LOCAL_PATH := $(call my-dir)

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
# The prebuilt ncnn is compiled without RTTI/exceptions; a subclass of ncnn::Layer
# built with RTTI would reference the missing typeinfo symbols at link time.
LOCAL_CXXFLAGS   := -O3 -std=c++14 -fopenmp -fno-rtti -fno-exceptions
# -static-openmp: bundle libomp, otherwise the APK would need a separate libomp.so
LOCAL_LDFLAGS    := -fopenmp -static-openmp
# -landroid: the prebuilt ncnn references AAsset* (model loading from assets)
LOCAL_LDLIBS     := -llog -landroid
LOCAL_STATIC_LIBRARIES := ncnn

# Don't strip debug builds
ifeq ($(NDK_DEBUG),1)
    cmd-strip :=
endif

include $(BUILD_SHARED_LIBRARY)
endif
