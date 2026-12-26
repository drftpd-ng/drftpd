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
#include "pattern.h"

#include "util.h"

#include <cstring>
#include <functional>
#include <vector>

namespace drftpd {

using Text = std::u32string;

namespace {

struct Set {
    std::vector<std::pair<char32_t, char32_t>> ranges;
    std::vector<Set> parts;        // any of these
    std::vector<Set> restrictions; // and all of these: &&
    bool negated = false;

    bool has(char32_t c) const {
        bool in = false;
        for (const auto &[from, to] : ranges) {
            in = in || (c >= from && c <= to);
        }
        for (const Set &part : parts) {
            in = in || part.has(c);
        }
        for (const Set &restriction : restrictions) {
            in = in && restriction.has(c);
        }
        return in != negated;
    }
};

char32_t swapCase(char32_t c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ? c ^ 32 : c;
}

bool isWord(char32_t c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
}

} // namespace

struct Pattern::Node {
    enum Type { Empty, Character, Sequence, Alternatives, Group, Repeat, Start, End, WordEdge, NoWordEdge, Look, Back }
            type = Empty;
    Set set;
    bool ignoreCase = false;
    std::vector<std::shared_ptr<const Node>> children;
    int group = -1;                                    // Group: -1 when it does not capture; Back
    int min = 0, max = 0;                              // Repeat, max -1: no limit
    enum Mode { Greedy, Lazy, Possessive } mode = Greedy;
    bool ahead = true, negated = false; // Look
};

using Node = Pattern::Node;
using NodePtr = std::shared_ptr<const Node>;

namespace {

class Compiler {
public:
    Compiler(const std::string &regex, bool ignoreCase) : _ignoreCase(ignoreCase) {
        for (size_t i = 0; i < regex.size();) {
            _p += char32_t(nextCodePoint(regex, i));
        }
    }

    NodePtr compile(int &groups, std::map<std::string, size_t> &names) {
        NodePtr node = alternatives(0);
        if (_i < _p.size()) {
            fail("unmatched )");
        }
        groups = _groups;
        names = _names;
        return node;
    }

private:
    [[noreturn]] void fail(const std::string &what) {
        throw PatternError(what + " near position " + std::to_string(_i));
    }
    bool more() const { return _i < _p.size(); }
    bool take(char32_t c) {
        if (more() && _p[_i] == c) {
            _i++;
            return true;
        }
        return false;
    }
    bool take(const char *text) {
        size_t n = strlen(text);
        for (size_t j = 0; j < n; j++) {
            if (_i + j >= _p.size() || _p[_i + j] != char32_t(text[j])) {
                return false;
            }
        }
        _i += n;
        return true;
    }

    NodePtr alternatives(int depth) {
        if (depth > 200) {
            fail("nested too deep");
        }
        bool ignoreCase = _ignoreCase;
        auto node = std::make_shared<Node>();
        node->type = Node::Alternatives;
        do {
            node->children.push_back(sequence(depth));
        } while (take(U'|'));
        _ignoreCase = ignoreCase;
        return node->children.size() == 1 ? node->children[0] : node;
    }

    NodePtr sequence(int depth) {
        auto node = std::make_shared<Node>();
        node->type = Node::Sequence;
        while (more() && _p[_i] != '|' && _p[_i] != ')') {
            if (take("\\Q")) {
                while (more() && !take("\\E")) {
                    node->children.push_back(character(_p[_i++]));
                }
                continue;
            }
            if (NodePtr item = atom(depth)) {
                node->children.push_back(quantified(item));
            }
        }
        return node;
    }

    NodePtr character(char32_t c) {
        Set set;
        set.ranges.emplace_back(c, c);
        return character(std::move(set));
    }
    NodePtr character(Set set) {
        auto node = std::make_shared<Node>();
        node->type = Node::Character;
        node->set = std::move(set);
        node->ignoreCase = _ignoreCase;
        return node;
    }
    NodePtr simple(Node::Type type) {
        auto node = std::make_shared<Node>();
        node->type = type;
        return node;
    }

    NodePtr atom(int depth) {
        char32_t c = _p[_i++];
        switch (c) {
            case '.': {
                Set set;
                for (char32_t end : {U'\n', U'\r', U'\u0085', U'\u2028', U'\u2029'}) {
                    set.ranges.emplace_back(end, end);
                }
                set.negated = true;
                return character(std::move(set));
            }
            case '^': return simple(Node::Start);
            case '$': return simple(Node::End);
            case '[': return character(brackets(0));
            case '(': return group(depth);
            case '*': case '+': case '?': fail("nothing to repeat");
            case '\\': return escape();
            default: return character(c);
        }
    }

    NodePtr group(int depth) {
        auto node = std::make_shared<Node>();
        node->type = Node::Group;
        if (take("?:")) {
            // does not capture
        } else if (take("?=") || take("?!") || take("?<=") || take("?<!")) {
            node->type = Node::Look;
            node->negated = _p[_i - 1] == '!';
            node->ahead = _p[_i - 2] == '?';
        } else if (take(U'?')) {
            if (take(U'<')) {
                std::string name;
                while (more() && _p[_i] != '>') {
                    appendUtf8(name, _p[_i++]);
                }
                if (!take(U'>')) {
                    fail("unfinished group name");
                }
                node->group = _groups++;
                _names[name] = size_t(_groups);
            } else {
                bool on = true, value = _ignoreCase;
                while (more() && _p[_i] != ')' && _p[_i] != ':') {
                    char32_t flag = _p[_i++];
                    if (flag == '-') {
                        on = false;
                    } else if (flag == 'i') {
                        value = on;
                    } else if (flag != 'u') {
                        fail("unsupported flag");
                    }
                }
                if (take(U')')) {
                    _ignoreCase = value; // up to the end of the group that this is in
                    return nullptr;
                }
                if (!take(U':')) {
                    fail("unfinished group");
                }
                bool outer = _ignoreCase;
                _ignoreCase = value;
                node->children.push_back(alternatives(depth + 1));
                _ignoreCase = outer;
                if (!take(U')')) {
                    fail("missing )");
                }
                return node;
            }
        } else {
            node->group = _groups++;
        }
        node->children.push_back(alternatives(depth + 1));
        if (!take(U')')) {
            fail("missing )");
        }
        return node;
    }

    int number() {
        if (!more() || _p[_i] < '0' || _p[_i] > '9') {
            fail("number expected");
        }
        int n = 0;
        while (more() && _p[_i] >= '0' && _p[_i] <= '9') {
            n = n * 10 + int(_p[_i++] - '0');
            if (n > 10000) {
                fail("number too large");
            }
        }
        return n;
    }

    NodePtr quantified(const NodePtr &item) {
        auto node = std::make_shared<Node>();
        node->type = Node::Repeat;
        if (take(U'*')) {
            node->max = -1;
        } else if (take(U'+')) {
            node->min = 1;
            node->max = -1;
        } else if (take(U'?')) {
            node->max = 1;
        } else if (take(U'{')) {
            node->min = node->max = number();
            if (take(U',')) {
                node->max = more() && _p[_i] == '}' ? -1 : number();
            }
            if (!take(U'}') || (node->max >= 0 && node->max < node->min)) {
                fail("invalid repetition");
            }
        } else {
            return item;
        }
        node->mode = take(U'?') ? Node::Lazy : take(U'+') ? Node::Possessive : Node::Greedy;
        node->children.push_back(item);
        return node;
    }

    char32_t hex(size_t digits) {
        char32_t value = 0;
        for (size_t j = 0; j < digits; j++) {
            char32_t c = more() ? _p[_i++] : 0;
            const char *digit = c && c < 128 ? strchr("0123456789abcdef", tolower(int(c))) : nullptr;
            if (!digit) {
                fail("hexadecimal digits expected");
            }
            value = value * 16 + char32_t(digit - "0123456789abcdef");
        }
        return value;
    }

    static Set ranges(std::initializer_list<std::pair<char32_t, char32_t>> list, bool negated = false) {
        Set set;
        set.ranges = list;
        set.negated = negated;
        return set;
    }

    /** What stands for several characters after a backslash; false for anything else. */
    bool classEscape(char32_t c, Set &set) {
        switch (c) {
            case 'd': case 'D': set = ranges({{'0', '9'}}, c == 'D'); return true;
            case 'w': case 'W': set = ranges({{'0', '9'}, {'a', 'z'}, {'A', 'Z'}, {'_', '_'}}, c == 'W'); return true;
            case 's': case 'S': set = ranges({{9, 13}, {' ', ' '}}, c == 'S'); return true;
            case 'p': case 'P': break;
            default: return false;
        }
        std::string name;
        if (take(U'{')) {
            while (more() && _p[_i] != '}') {
                appendUtf8(name, _p[_i++]);
            }
            if (!take(U'}')) {
                fail("missing }");
            }
        } else if (more()) {
            appendUtf8(name, _p[_i++]);
        }
        static const std::vector<std::pair<const char *, Set>> properties = {
                {"ASCII", ranges({{0, 127}})}, {"Lower", ranges({{'a', 'z'}})}, {"Upper", ranges({{'A', 'Z'}})},
                {"Alpha", ranges({{'a', 'z'}, {'A', 'Z'}})}, {"Digit", ranges({{'0', '9'}})},
                {"Alnum", ranges({{'a', 'z'}, {'A', 'Z'}, {'0', '9'}})},
                {"Punct", ranges({{'!', '/'}, {':', '@'}, {'[', '`'}, {'{', '~'}})},
                {"Graph", ranges({{'!', '~'}})}, {"Print", ranges({{' ', '~'}})},
                {"Blank", ranges({{' ', ' '}, {9, 9}})}, {"Cntrl", ranges({{0, 31}, {127, 127}})},
                {"XDigit", ranges({{'0', '9'}, {'a', 'f'}, {'A', 'F'}})}, {"Space", ranges({{9, 13}, {' ', ' '}})}};
        for (const auto &[known, value] : properties) {
            if (name == known) {
                set = value;
                set.negated = c == 'P';
                return true;
            }
        }
        fail("\\p{" + name + "} is not supported");
    }

    char32_t characterEscape(char32_t c) {
        switch (c) {
            case 't': return '\t';
            case 'n': return '\n';
            case 'r': return '\r';
            case 'f': return '\f';
            case 'a': return 7;
            case 'e': return 27;
            case 'x': return hex(2);
            case 'u': return hex(4);
            default:
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                    fail("unsupported escape");
                }
                return c;
        }
    }

    NodePtr escape() {
        if (!more()) {
            fail("nothing after \\");
        }
        char32_t c = _p[_i++];
        if (c == 'b' || c == 'B') {
            return simple(c == 'b' ? Node::WordEdge : Node::NoWordEdge);
        }
        if (c == 'A' || c == 'z' || c == 'Z') {
            return simple(c == 'A' ? Node::Start : Node::End);
        }
        if (c >= '1' && c <= '9') {
            auto node = std::make_shared<Node>();
            node->type = Node::Back;
            node->group = int(c - '1');
            node->ignoreCase = _ignoreCase;
            if (node->group >= _groups) {
                fail("reference to a group that is not there");
            }
            return node;
        }
        Set set;
        return classEscape(c, set) ? character(std::move(set)) : character(characterEscape(c));
    }

    /** After the [ */
    Set brackets(int depth) {
        if (depth > 20) {
            fail("nested too deep");
        }
        Set set;
        set.negated = take(U'^');
        bool first = true;
        while (more() && (first || _p[_i] != ']')) {
            first = false;
            if (take("&&")) {
                set.restrictions.push_back(brackets(depth + 1)); // all up to the ]
                return set;
            }
            char32_t c = _p[_i++];
            Set part;
            if (c == '[') {
                set.parts.push_back(brackets(depth + 1));
                continue;
            }
            if (c == '\\') {
                if (!more()) {
                    break;
                }
                c = _p[_i++];
                if (classEscape(c, part)) {
                    set.parts.push_back(std::move(part));
                    continue;
                }
                c = characterEscape(c);
            }
            char32_t to = c;
            if (_i + 1 < _p.size() && _p[_i] == '-' && _p[_i + 1] != ']' && _p[_i + 1] != '[') {
                _i++;
                to = _p[_i++];
                if (to == '\\' && more()) {
                    to = characterEscape(_p[_i++]);
                }
                if (to < c) {
                    fail("invalid range");
                }
            }
            set.ranges.emplace_back(c, to);
        }
        if (!take(U']')) {
            fail("missing ]");
        }
        return set;
    }

    Text _p;
    size_t _i = 0;
    bool _ignoreCase;
    int _groups = 0;
    std::map<std::string, size_t> _names;
};

class Matcher {
public:
    using Next = std::function<bool(size_t)>;

    Matcher(const Text &text, int groups) : _t(text), _groups(size_t(groups), {std::u32string::npos, 0}) {}

    const std::vector<std::pair<size_t, size_t>> &groups() const { return _groups; }

    bool match(const Node &node, size_t at, const Next &next) {
        if (++_steps > 2000000 || ++_depth > 3000) {
            throw PatternError("The pattern is too slow for this text");
        }
        bool result = tryMatch(node, at, next);
        _depth--;
        return result;
    }

private:
    bool isAt(const Node &node, size_t at) const {
        return at < _t.size() && (node.set.has(_t[at]) || (node.ignoreCase && node.set.has(swapCase(_t[at]))));
    }

    bool tryMatch(const Node &node, size_t at, const Next &next) {
        switch (node.type) {
            case Node::Empty: return next(at);
            case Node::Character: return isAt(node, at) && next(at + 1);
            case Node::Sequence: return sequence(node, 0, at, next);
            case Node::Alternatives:
                for (const NodePtr &child : node.children) {
                    if (match(*child, at, next)) {
                        return true;
                    }
                }
                return false;
            case Node::Group: {
                if (node.group < 0) {
                    return match(*node.children[0], at, next);
                }
                auto &group = _groups[size_t(node.group)];
                auto before = group;
                if (match(*node.children[0], at, [&](size_t end) {
                    auto inner = group;
                    group = {at, end};
                    if (next(end)) {
                        return true;
                    }
                    group = inner;
                    return false;
                })) {
                    return true;
                }
                group = before;
                return false;
            }
            case Node::Repeat: return repeat(node, at, next);
            case Node::Start: return at == 0 && next(at);
            case Node::End:
                // also before a line end at the end of the text
                return (at == _t.size() || (at + 1 == _t.size() && _t[at] == '\n')) && next(at);
            case Node::WordEdge: case Node::NoWordEdge: {
                bool edge = (at > 0 && isWord(_t[at - 1])) != (at < _t.size() && isWord(_t[at]));
                return edge == (node.type == Node::WordEdge) && next(at);
            }
            case Node::Look: {
                bool found = false;
                if (node.ahead) {
                    found = match(*node.children[0], at, [](size_t) { return true; });
                } else {
                    for (size_t from = at + 1; !found && from-- > 0;) {
                        found = match(*node.children[0], from, [&](size_t end) { return end == at; });
                    }
                }
                return found != node.negated && next(at);
            }
            case Node::Back: {
                auto [from, to] = _groups[size_t(node.group)];
                if (from == std::u32string::npos || _t.size() - at < to - from) {
                    return false;
                }
                for (size_t i = from; i < to; i++, at++) {
                    if (_t[i] != _t[at] && !(node.ignoreCase && swapCase(_t[i]) == _t[at])) {
                        return false;
                    }
                }
                return next(at);
            }
        }
        return false;
    }

    bool sequence(const Node &node, size_t child, size_t at, const Next &next) {
        // characters need no recursion
        while (child < node.children.size() && node.children[child]->type == Node::Character) {
            if (!isAt(*node.children[child], at)) {
                return false;
            }
            child++;
            at++;
        }
        if (child == node.children.size()) {
            return next(at);
        }
        return match(*node.children[child], at, [&, child](size_t end) {
            return sequence(node, child + 1, end, next);
        });
    }

    bool repeat(const Node &node, size_t at, const Next &next) {
        const Node &item = *node.children[0];
        size_t max = node.max < 0 ? std::u32string::npos : size_t(node.max), min = size_t(node.min);
        if (item.type == Node::Character) {
            size_t count = 0;
            if (node.mode == Node::Lazy) {
                for (;; count++) {
                    if (count >= min && next(at + count)) {
                        return true;
                    }
                    if (count == max || !isAt(item, at + count)) {
                        return false;
                    }
                }
            }
            while (count < max && isAt(item, at + count)) {
                count++;
            }
            _steps += long(count);
            if (count < min) {
                return false;
            }
            if (node.mode == Node::Possessive) {
                return next(at + count);
            }
            for (size_t n = count + 1; n-- > min;) {
                if (next(at + n)) {
                    return true;
                }
            }
            return false;
        }
        if (node.mode == Node::Possessive) {
            size_t count = 0, end = at;
            while (count < max && match(item, end, [&](size_t to) {
                bool moved = to != end || count < min;
                at = to;
                return moved;
            })) {
                end = at;
                count++;
            }
            return count >= min && next(end);
        }
        return repeatFrom(node, 0, min, max, at, next);
    }

    bool repeatFrom(const Node &node, size_t count, size_t min, size_t max, size_t at, const Next &next) {
        auto again = [&] {
            return count < max && match(*node.children[0], at, [&](size_t end) {
                return (end != at || count < min) && repeatFrom(node, count + 1, min, max, end, next);
            });
        };
        if (count < min) {
            return again();
        }
        return node.mode == Node::Lazy ? next(at) || again() : again() || next(at);
    }

    const Text &_t;
    std::vector<std::pair<size_t, size_t>> _groups;
    long _steps = 0;
    int _depth = 0;
};

Text decode(std::string_view text) {
    Text out;
    for (size_t i = 0; i < text.size();) {
        out += char32_t(nextCodePoint(text, i));
    }
    return out;
}

} // namespace

Pattern::Pattern(const std::string &regex, bool ignoreCase) : _text(regex) {
    try {
        _root = Compiler(regex, ignoreCase).compile(_groups, _names);
    } catch (const PatternError &e) {
        throw PatternError("Invalid pattern '" + regex + "': " + e.what());
    }
}

Pattern Pattern::glob(const std::string &glob, bool ignoreCase) {
    std::string regex;
    bool inSet = false;
    for (size_t i = 0; i < glob.size(); i++) {
        char c = glob[i];
        char next = i + 1 < glob.size() ? glob[i + 1] : 0;
        if (c == '*' || c == '?') {
            regex += inSet ? std::string(1, c) : c == '*' ? ".*" : ".";
        } else if (c == '[') {
            inSet = true;
            regex += '[';
            if (next == '!' || next == '^') {
                regex += '^';
                i++;
            } else if (next == ']') {
                regex += "\\]";
                i++;
            }
        } else if (c == ']') {
            inSet = false;
            regex += ']';
        } else if (c == '\\') {
            regex += '\\';
            regex += next && strchr("*?[]", next) ? glob[++i] : '\\';
        } else {
            if (!inSet && strchr("+()|^$.{}", c)) {
                regex += '\\';
            }
            regex += c;
        }
    }
    return Pattern(regex, ignoreCase);
}

bool Pattern::matches(std::string_view text) const {
    Text decoded = decode(text);
    Matcher matcher(decoded, _groups);
    return matcher.match(*_root, 0, [&](size_t end) { return end == decoded.size(); });
}

std::optional<std::vector<std::string>> Pattern::groups(std::string_view text) const {
    Text decoded = decode(text);
    Matcher matcher(decoded, _groups);
    std::vector<std::string> groups{std::string(text)};
    auto isEnd = [&](size_t end) {
        if (end != decoded.size()) {
            return false;
        }
        for (const auto &[from, to] : matcher.groups()) {
            groups.emplace_back();
            for (size_t i = from; i < to && i < decoded.size(); i++) {
                appendUtf8(groups.back(), uint32_t(decoded[i]));
            }
        }
        return true;
    };
    return matcher.match(*_root, 0, isEnd) ? std::optional(groups) : std::nullopt;
}

size_t Pattern::groupNamed(const std::string &name) const {
    auto found = _names.find(name);
    return found == _names.end() ? 0 : found->second;
}

bool Pattern::find(std::string_view text) const {
    Text decoded = decode(text);
    Matcher matcher(decoded, _groups);
    for (size_t at = 0; at <= decoded.size(); at++) {
        if (matcher.match(*_root, at, [](size_t) { return true; })) {
            return true;
        }
    }
    return false;
}

std::string Pattern::replaceAll(std::string_view text, const std::string &replacement) const {
    Text decoded = decode(text);
    std::string result;
    for (size_t at = 0; at <= decoded.size();) {
        size_t end = std::u32string::npos;
        Matcher matcher(decoded, _groups);
        if (matcher.match(*_root, at, [&end](size_t to) { end = to; return true; })) {
            result += replacement;
        }
        size_t next = end == std::u32string::npos || end == at ? at + 1 : end;
        if (next == at + 1 && end != next && at < decoded.size()) {
            appendUtf8(result, decoded[at]); // nothing of it was matched
        }
        at = next;
    }
    return result;
}

} // namespace drftpd
