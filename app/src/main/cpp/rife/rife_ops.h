// CPU-only Warp layer for RIFE (ncnn).
//
// Adapted from https://github.com/nihui/rife-ncnn-vulkan (MIT License,
// Copyright (c) 2020 nihui). The Vulkan pipeline parts were removed: this
// project runs RIFE on the CPU only, see rife_jni.cpp.

#ifndef RIFE_OPS_H
#define RIFE_OPS_H

#include <vector>

// ncnn
#include "layer.h"

class Warp : public ncnn::Layer
{
public:
    Warp();

    virtual int forward(const std::vector<ncnn::Mat>& bottom_blobs, std::vector<ncnn::Mat>& top_blobs, const ncnn::Option& opt) const;
};

#endif // RIFE_OPS_H
