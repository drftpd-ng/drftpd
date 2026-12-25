/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
#pragma once

#include <iostream>
#include <string>

/** A minimal test helper, so that the build needs no test framework. */
inline int checks = 0;
inline int failures = 0;

#define CHECK(condition)                                                                                              \
    do {                                                                                                              \
        ++checks;                                                                                                     \
        if (!(condition)) {                                                                                           \
            ++failures;                                                                                               \
            std::cerr << __FILE__ << ":" << __LINE__ << ": failed: " #condition "\n";                                 \
        }                                                                                                             \
    } while (false)

#define CHECK_EQUAL(actual, expected)                                                                                 \
    do {                                                                                                              \
        ++checks;                                                                                                     \
        const auto a = (actual);                                                                                      \
        const decltype(a) e = (expected);                                                                             \
        if (!(a == e)) {                                                                                              \
            ++failures;                                                                                               \
            std::cerr << __FILE__ << ":" << __LINE__ << ": " #actual " is <" << a << ">, not <" << e << ">\n";        \
        }                                                                                                             \
    } while (false)

#define CHECK_THROWS(expression, type)                                                                                \
    do {                                                                                                              \
        ++checks;                                                                                                     \
        bool thrown = false;                                                                                          \
        try {                                                                                                         \
            (void) (expression);                                                                                      \
        } catch (const type &) {                                                                                      \
            thrown = true;                                                                                            \
        }                                                                                                             \
        if (!thrown) {                                                                                                \
            ++failures;                                                                                               \
            std::cerr << __FILE__ << ":" << __LINE__ << ": " #expression " did not throw " #type "\n";                \
        }                                                                                                             \
    } while (false)
