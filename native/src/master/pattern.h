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

#include <map>
#include <memory>
#include <optional>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace drftpd {

struct PatternError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

/**
 * A regular expression of the configuration, with the syntax of java.util.regex that such patterns use. The regular
 * expressions of the C++ library lack parts of it (\p{ASCII}, (?i), possessive quantifiers).
 */
class Pattern {
public:
    explicit Pattern(const std::string &regex, bool ignoreCase = false); // throws PatternError
    /** With *, ? and [...] as in the paths of perms.conf. */
    static Pattern glob(const std::string &glob, bool ignoreCase = false);

    /** Both throw PatternError when the pattern is far too slow for this text. */
    bool matches(std::string_view text) const; // all of it
    bool find(std::string_view text) const;
    /** For a match of all of the text: the match, and then what each group matched, empty when it did not take part. */
    std::optional<std::vector<std::string>> groups(std::string_view text) const;
    /** The place of (?<name>...) in groups(), 0 when there is no such group. */
    size_t groupNamed(const std::string &name) const;
    /** The replacement is plain text. */
    std::string replaceAll(std::string_view text, const std::string &replacement) const;
    const std::string &text() const { return _text; }

    struct Node;

private:
    std::string _text;
    std::shared_ptr<const Node> _root;
    int _groups = 0;
    std::map<std::string, size_t> _names;
};

} // namespace drftpd
