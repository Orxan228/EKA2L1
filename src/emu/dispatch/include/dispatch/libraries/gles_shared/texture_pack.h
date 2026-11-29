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
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

#pragma once

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_set>
#include <vector>

namespace eka2l1::dispatch {
    // Dolphin style texture packs for GLES games.
    //
    // Every 2D level 0 upload is identified by its size, format and a hash of
    // its pixels. With dumping on, the image is written once to
    // textures/dump/<name>.png. With replacing on, a file of the same name in
    // textures/replace/ is uploaded instead, as long as it is an exact integer
    // multiple of the original size. The game keeps seeing the original size;
    // only the host texture gets bigger.
    struct texture_pack_image {
        std::vector<std::uint8_t> rgba;
        std::int32_t width = 0;
        std::int32_t height = 0;
        std::int32_t scale = 1;
    };

    class texture_pack {
        bool dump_ = false;
        bool replace_ = false;
        bool configured_ = false;

        std::string dump_dir_;
        std::string replace_dir_;

        std::unordered_set<std::string> available_;
        std::unordered_set<std::string> dumped_;
        std::mutex lock_;

    public:
        void configure(const bool dump, const bool replace, const std::string &root);

        bool active() const {
            return dump_ || replace_;
        }

        // Empty when the format is not one we handle.
        std::string make_name(const void *data, const std::int32_t width, const std::int32_t height,
            const std::uint32_t format, const std::uint32_t data_type, const std::int32_t alignment);

        void dump(const std::string &name, const void *data, const std::int32_t width, const std::int32_t height,
            const std::uint32_t format, const std::uint32_t data_type, const std::int32_t alignment);

        bool find_replacement(const std::string &name, const std::int32_t width, const std::int32_t height,
            texture_pack_image &out);
    };

    // Converts a GLES client image to tightly packed RGBA8. Returns false for
    // formats that have no unambiguous RGBA form (alpha, luminance).
    bool texture_pack_to_rgba(std::vector<std::uint8_t> &out, const void *data, const std::int32_t width,
        const std::int32_t height, const std::uint32_t format, const std::uint32_t data_type,
        const std::int32_t alignment);

    texture_pack &get_texture_pack();
}
