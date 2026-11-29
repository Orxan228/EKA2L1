/*
 * Copyright (c) 2026 EKA2L1 Team.
 *
 * This file is part of EKA2L1 project.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

#include <dispatch/libraries/egl/def.h>
#include <dispatch/libraries/gles_shared/texture_pack.h>

#include <common/log.h>

#include <filesystem>
#include <system_error>

#include <fmt/format.h>
#include <xxhash.h>

// Private copies, same as dispatch/src/image.cpp: the frontends link their own
// stb implementations and these must not clash with them.
#define STB_IMAGE_STATIC
#define STB_IMAGE_IMPLEMENTATION
#define STBI_ONLY_PNG
#include <stb_image.h>

#define STB_IMAGE_WRITE_STATIC
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include <stb_image_write.h>

namespace eka2l1::dispatch {
    static constexpr std::int32_t MAX_REPLACEMENT_SCALE = 8;

    static std::int32_t bytes_per_pixel(const std::uint32_t format, const std::uint32_t data_type) {
        switch (data_type) {
        case GL_UNSIGNED_BYTE_EMU:
            switch (format) {
            case GL_RGBA_EMU:
                return 4;

            case GL_RGB_EMU:
                return 3;

            default:
                return 0;
            }

        case GL_UNSIGNED_SHORT_5_6_5_EMU:
            return (format == GL_RGB_EMU) ? 2 : 0;

        case GL_UNSIGNED_SHORT_4_4_4_4_EMU:
        case GL_UNSIGNED_SHORT_5_5_5_1_EMU:
            return (format == GL_RGBA_EMU) ? 2 : 0;

        default:
            break;
        }

        return 0;
    }

    static std::size_t row_pitch(const std::int32_t width, const std::int32_t bpp, const std::int32_t alignment) {
        const std::size_t raw = static_cast<std::size_t>(width) * bpp;
        const std::size_t align = (alignment > 0) ? static_cast<std::size_t>(alignment) : 1;
        return (raw + align - 1) / align * align;
    }

    static std::uint8_t expand_bits(const std::uint32_t value, const std::uint32_t bits) {
        const std::uint32_t max = (1u << bits) - 1;
        return static_cast<std::uint8_t>((value * 255 + max / 2) / max);
    }

    bool texture_pack_to_rgba(std::vector<std::uint8_t> &out, const void *data, const std::int32_t width,
        const std::int32_t height, const std::uint32_t format, const std::uint32_t data_type,
        const std::int32_t alignment) {
        const std::int32_t bpp = bytes_per_pixel(format, data_type);
        if (!bpp || !data || (width <= 0) || (height <= 0)) {
            return false;
        }

        const std::size_t pitch = row_pitch(width, bpp, alignment);
        out.resize(static_cast<std::size_t>(width) * height * 4);

        const std::uint8_t *src = reinterpret_cast<const std::uint8_t *>(data);
        std::uint8_t *dst = out.data();

        for (std::int32_t y = 0; y < height; y++) {
            const std::uint8_t *row = src + pitch * y;

            for (std::int32_t x = 0; x < width; x++, dst += 4) {
                const std::uint8_t *px = row + x * bpp;

                if (data_type == GL_UNSIGNED_BYTE_EMU) {
                    dst[0] = px[0];
                    dst[1] = px[1];
                    dst[2] = px[2];
                    dst[3] = (bpp == 4) ? px[3] : 255;
                    continue;
                }

                const std::uint32_t v = px[0] | (static_cast<std::uint32_t>(px[1]) << 8);

                switch (data_type) {
                case GL_UNSIGNED_SHORT_5_6_5_EMU:
                    dst[0] = expand_bits((v >> 11) & 0x1F, 5);
                    dst[1] = expand_bits((v >> 5) & 0x3F, 6);
                    dst[2] = expand_bits(v & 0x1F, 5);
                    dst[3] = 255;
                    break;

                case GL_UNSIGNED_SHORT_4_4_4_4_EMU:
                    dst[0] = expand_bits((v >> 12) & 0xF, 4);
                    dst[1] = expand_bits((v >> 8) & 0xF, 4);
                    dst[2] = expand_bits((v >> 4) & 0xF, 4);
                    dst[3] = expand_bits(v & 0xF, 4);
                    break;

                case GL_UNSIGNED_SHORT_5_5_5_1_EMU:
                    dst[0] = expand_bits((v >> 11) & 0x1F, 5);
                    dst[1] = expand_bits((v >> 6) & 0x1F, 5);
                    dst[2] = expand_bits((v >> 1) & 0x1F, 5);
                    dst[3] = (v & 1) ? 255 : 0;
                    break;

                default:
                    return false;
                }
            }
        }

        return true;
    }

    void texture_pack::configure(const bool dump, const bool replace, const std::string &root) {
        const std::lock_guard<std::mutex> guard(lock_);

        if (configured_) {
            return;
        }

        configured_ = true;
        dump_ = dump;
        replace_ = replace;

        const std::filesystem::path base(root);
        dump_dir_ = (base / "dump").string();
        replace_dir_ = (base / "replace").string();

        std::error_code ec;

        if (dump_) {
            std::filesystem::create_directories(dump_dir_, ec);
            if (ec) {
                LOG_WARN(HLE_DISPATCHER, "Texture dump folder {} can't be created, dumping is off", dump_dir_);
                dump_ = false;
            }
        }

        if (replace_) {
            for (const auto &entry : std::filesystem::directory_iterator(replace_dir_, ec)) {
                if (entry.is_regular_file(ec) && (entry.path().extension() == ".png")) {
                    available_.insert(entry.path().stem().string());
                }
            }

            if (available_.empty()) {
                replace_ = false;
            } else {
                LOG_INFO(HLE_DISPATCHER, "Texture pack: {} replacement textures found", available_.size());
            }
        }
    }

    std::string texture_pack::make_name(const void *data, const std::int32_t width, const std::int32_t height,
        const std::uint32_t format, const std::uint32_t data_type, const std::int32_t alignment) {
        const std::int32_t bpp = bytes_per_pixel(format, data_type);
        if (!bpp || !data || (width <= 0) || (height <= 0)) {
            return {};
        }

        // Hash row by row: the alignment padding at the end of each row is not
        // part of the image and may hold anything.
        const std::size_t pitch = row_pitch(width, bpp, alignment);
        const std::size_t row_bytes = static_cast<std::size_t>(width) * bpp;
        const std::uint8_t *src = reinterpret_cast<const std::uint8_t *>(data);

        XXH64_state_t *state = XXH64_createState();
        XXH64_reset(state, 0);

        for (std::int32_t y = 0; y < height; y++) {
            XXH64_update(state, src + pitch * y, row_bytes);
        }

        const std::uint64_t hash = XXH64_digest(state);
        XXH64_freeState(state);

        return fmt::format("tex_{}x{}_{:04x}_{:04x}_{:016x}", width, height, format, data_type, hash);
    }

    void texture_pack::dump(const std::string &name, const void *data, const std::int32_t width,
        const std::int32_t height, const std::uint32_t format, const std::uint32_t data_type,
        const std::int32_t alignment) {
        if (!dump_ || name.empty()) {
            return;
        }

        {
            const std::lock_guard<std::mutex> guard(lock_);
            if (!dumped_.insert(name).second) {
                return;
            }
        }

        std::vector<std::uint8_t> rgba;
        if (!texture_pack_to_rgba(rgba, data, width, height, format, data_type, alignment)) {
            return;
        }

        const std::string path = (std::filesystem::path(dump_dir_) / (name + ".png")).string();
        if (!stbi_write_png(path.c_str(), width, height, 4, rgba.data(), width * 4)) {
            LOG_WARN(HLE_DISPATCHER, "Failed to dump texture to {}", path);
        }
    }

    bool texture_pack::find_replacement(const std::string &name, const std::int32_t width, const std::int32_t height,
        texture_pack_image &out) {
        if (!replace_ || name.empty()) {
            return false;
        }

        {
            const std::lock_guard<std::mutex> guard(lock_);
            if (available_.find(name) == available_.end()) {
                return false;
            }
        }

        const std::string path = (std::filesystem::path(replace_dir_) / (name + ".png")).string();

        int w = 0;
        int h = 0;
        int channels = 0;

        stbi_uc *pixels = stbi_load(path.c_str(), &w, &h, &channels, 4);
        if (!pixels) {
            LOG_WARN(HLE_DISPATCHER, "Replacement texture {} can't be read", path);
            return false;
        }

        // Only exact integer scales: everything the game later does with this
        // texture (sub updates, copies) is in its original pixel units.
        const std::int32_t scale = w / width;
        const bool fits = (scale >= 1) && (scale <= MAX_REPLACEMENT_SCALE) && (w == width * scale) && (h == height * scale);

        if (!fits) {
            LOG_WARN(HLE_DISPATCHER, "Replacement {} is {}x{}, which is not an integer multiple of {}x{}, ignored",
                name, w, h, width, height);
            stbi_image_free(pixels);
            return false;
        }

        out.width = w;
        out.height = h;
        out.scale = scale;
        out.rgba.assign(pixels, pixels + static_cast<std::size_t>(w) * h * 4);

        stbi_image_free(pixels);
        return true;
    }

    texture_pack &get_texture_pack() {
        static texture_pack pack;
        return pack;
    }
}
