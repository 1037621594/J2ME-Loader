// CPU-only Warp layer for RIFE (ncnn).
//
// Adapted from https://github.com/nihui/rife-ncnn-vulkan (MIT License,
// Copyright (c) 2020 nihui): src/warp.cpp, keeping only the CPU forward pass.

#include "rife_ops.h"

#include <algorithm>
#include <cmath>

using namespace ncnn;

Warp::Warp()
{
#if NCNN_VULKAN
    support_vulkan = false;
#endif
}

int Warp::forward(const std::vector<Mat>& bottom_blobs, std::vector<Mat>& top_blobs, const Option& opt) const
{
    const Mat& image_blob = bottom_blobs[0];
    const Mat& flow_blob = bottom_blobs[1];

    const int w = image_blob.w;
    const int h = image_blob.h;
    const int channels = image_blob.c;

    Mat& top_blob = top_blobs[0];
    top_blob.create(w, h, channels);
    if (top_blob.empty())
        return -100;

    #pragma omp parallel for num_threads(opt.num_threads)
    for (int q = 0; q < channels; q++)
    {
        float* outptr = top_blob.channel(q);

        const Mat image = image_blob.channel(q);

        const float* fxptr = flow_blob.channel(0);
        const float* fyptr = flow_blob.channel(1);

        for (int y = 0; y < h; y++)
        {
            for (int x = 0; x < w; x++)
            {
                const float flow_x = fxptr[0];
                const float flow_y = fyptr[0];

                const float sample_x = x + flow_x;
                const float sample_y = y + flow_y;

                // bilinear interpolate
                int x0 = (int)std::floor(sample_x);
                int y0 = (int)std::floor(sample_y);
                int x1 = x0 + 1;
                int y1 = y0 + 1;

                x0 = std::min(std::max(x0, 0), w - 1);
                y0 = std::min(std::max(y0, 0), h - 1);
                x1 = std::min(std::max(x1, 0), w - 1);
                y1 = std::min(std::max(y1, 0), h - 1);

                const float alpha = sample_x - x0;
                const float beta = sample_y - y0;

                const float v0 = image.row(y0)[x0];
                const float v1 = image.row(y0)[x1];
                const float v2 = image.row(y1)[x0];
                const float v3 = image.row(y1)[x1];

                const float v4 = v0 * (1 - alpha) + v1 * alpha;
                const float v5 = v2 * (1 - alpha) + v3 * alpha;

                outptr[0] = v4 * (1 - beta) + v5 * beta;

                outptr += 1;

                fxptr += 1;
                fyptr += 1;
            }
        }
    }

    return 0;
}
