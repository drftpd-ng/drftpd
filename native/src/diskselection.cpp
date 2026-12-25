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
#include "storage.h"

#include "net.h"

#include <cmath>
#include <random>
#include <regex>

namespace drftpd {

namespace {

struct Score {
    RootPtr root;
    int64_t points = 0;
};
using Scores = std::vector<Score>;

void remove(Scores &scores, const RootPtr &root) {
    std::erase_if(scores, [&](const Score &s) { return s.root == root; });
}

void add(Scores &scores, const RootPtr &root, int64_t points) {
    for (Score &s : scores) { // a root that an earlier filter removed stays out
        if (s.root == root) {
            s.points += points;
        }
    }
}

/** The assign key: "all", or roots with points: "1+100 2-50 3+remove 4". */
struct Assign {
    struct Item {
        RootPtr root;
        int64_t points;
        bool remove;
    };
    bool all = false;
    std::vector<Item> items;

    Assign(const std::string &text, const std::vector<RootPtr> &roots) {
        std::string clean = trim(text);
        std::erase(clean, ',');
        for (const std::string &part : split(clean, ' ')) {
            if (part.empty()) {
                continue;
            }
            if (part == "all") {
                all = true;
                continue;
            }
            size_t sign = part.find_first_of("+-");
            int64_t index = parseLong(part.substr(0, sign));
            if (index < 1 || size_t(index) > roots.size()) {
                throw std::runtime_error("You are trying to assign points to a root that doesn't exist: " + part);
            }
            std::string points = sign == std::string::npos ? "0" : part.substr(sign + 1);
            bool remove = points == "remove";
            int64_t value = remove ? 0 : parseLong(points);
            items.push_back({roots[size_t(index - 1)], part[sign == std::string::npos ? 0 : sign] == '-' ? -value
                    : value, remove});
        }
    }

    void removeOthers(const std::vector<RootPtr> &roots) { // assume.remove
        for (const RootPtr &root : roots) {
            if (!covers(root)) {
                items.push_back({root, 0, true});
            }
        }
    }

    bool covers(const RootPtr &root) const {
        return all || std::any_of(items.begin(), items.end(), [&](const Item &i) { return i.root == root; });
    }

    void apply(Scores &scores) const {
        for (const Item &i : items) {
            if (i.remove) {
                remove(scores, i.root);
            } else {
                add(scores, i.root, i.points);
            }
        }
    }
};

/** "2", "*2/3" or "remove" (0: a root without enough space is not used at all). */
double parseMultiplier(const std::string &text) {
    if (equalsIgnoreCase(text, "remove")) {
        return 0;
    }
    double result = 1;
    for (size_t i = 0; i < text.size();) {
        bool divide = text[i] == '/';
        i += text[i] == '/' || text[i] == '*';
        size_t end = std::min(text.find_first_of("*/", i), text.size());
        double value = std::stod(text.substr(i, end - i));
        result = divide ? result / value : result * value;
        i = end;
    }
    return result;
}

} // namespace

struct DiskSelection::Filter {
    virtual ~Filter() = default;
    virtual void process(Scores &scores, const std::string &path) const = 0;
};

namespace {

struct MinFreeSpace : DiskSelection::Filter {
    int64_t minimum;
    double multiplier;
    Assign assign;
    MinFreeSpace(int64_t minimum, double multiplier, Assign assign)
        : minimum(minimum), multiplier(multiplier), assign(std::move(assign)) {}
    void process(Scores &scores, const std::string &) const override {
        assign.apply(scores);
        for (const Score &s : Scores(scores)) {
            int64_t free = s.root->space().free;
            if (assign.covers(s.root) && free < minimum) {
                if (multiplier == 0) {
                    remove(scores, s.root);
                } else {
                    add(scores, s.root, -int64_t(double(minimum - free) * multiplier));
                }
            }
        }
    }
};

struct Cycle : DiskSelection::Filter {
    void process(Scores &scores, const std::string &) const override {
        Score *best = nullptr;
        for (Score &s : scores) {
            if (!best || s.points > best->points
                    || (s.points == best->points && s.root->lastUsed() < best->root->lastUsed())) {
                best = &s;
            }
        }
        if (best) {
            best->points++;
        }
    }
};

struct RandomSpread : DiskSelection::Filter {
    std::vector<RootPtr> roots;
    explicit RandomSpread(std::vector<RootPtr> roots) : roots(std::move(roots)) {}
    void process(Scores &scores, const std::string &) const override {
        static thread_local std::mt19937 random{std::random_device{}()};
        add(scores, roots[std::uniform_int_distribution<size_t>(0, roots.size() - 1)(random)], 1);
    }
};

struct Priority : DiskSelection::Filter {
    Assign assign;
    explicit Priority(Assign assign) : assign(std::move(assign)) {}
    void process(Scores &scores, const std::string &) const override { assign.apply(scores); }
};

struct MatchDir : DiskSelection::Filter {
    std::function<bool(const std::string &)> matches;
    bool negate;
    Assign assign;
    MatchDir(std::function<bool(const std::string &)> matches, bool negate, Assign assign)
        : matches(std::move(matches)), negate(negate), assign(std::move(assign)) {}
    void process(Scores &scores, const std::string &path) const override {
        if (matches(path) != negate) {
            assign.apply(scores);
        }
    }
};

} // namespace

DiskSelection::DiskSelection(const Properties &p, std::vector<RootPtr> roots) : _roots(std::move(roots)) {
    for (int i = 1; const std::string *setting = p.find(std::to_string(i) + ".filter"); i++) {
        std::string prefix = std::to_string(i) + ".", name = trim(*setting);
        try {
            if (equalsIgnoreCase(name, "minfreespace")) {
                _filters.push_back(std::make_unique<MinFreeSpace>(parseBytes(p.require(prefix + "minfreespace")),
                        parseMultiplier(trim(p.get(prefix + "multiplier", "0"))),
                        Assign(p.get(prefix + "assign", "all"), _roots)));
            } else if (equalsIgnoreCase(name, "cycle")) {
                _filters.push_back(std::make_unique<Cycle>());
            } else if (equalsIgnoreCase(name, "randomspread")) {
                _filters.push_back(std::make_unique<RandomSpread>(_roots));
            } else if (equalsIgnoreCase(name, "priority")) {
                _filters.push_back(std::make_unique<Priority>(Assign(p.require(prefix + "assign"), _roots)));
            } else if (equalsIgnoreCase(name, "matchdir") || equalsIgnoreCase(name, "matchdirex")) {
                Assign assign(p.require(prefix + "assign"), _roots);
                if (p.isTrue(prefix + "assume.remove", false)) {
                    assign.removeOthers(_roots);
                }
                std::string pattern = p.require(prefix + "match");
                std::function<bool(const std::string &)> matches;
                if (equalsIgnoreCase(name, "matchdir")) {
                    matches = [pattern](const std::string &path) { return globMatches(pattern, path, true); };
                } else {
                    std::regex regex(pattern, std::regex::ECMAScript | std::regex::icase | std::regex::optimize);
                    matches = [regex](const std::string &path) { return std::regex_search(path, regex); };
                }
                _filters.push_back(std::make_unique<MatchDir>(matches, p.isTrue(prefix + "negate.expression", false),
                        std::move(assign)));
            } else {
                throw std::runtime_error("there is no such filter");
            }
        } catch (const std::exception &e) {
            throw std::runtime_error("diskselection.conf: " + prefix + "filter=" + name + ": " + e.what());
        }
    }
}

DiskSelection::~DiskSelection() = default;

RootPtr DiskSelection::bestRoot(const std::string &directory) const {
    Scores scores;
    for (const RootPtr &root : _roots) {
        scores.push_back({root});
    }
    for (const auto &filter : _filters) {
        filter->process(scores, directory);
    }
    const Score *best = nullptr;
    for (const Score &s : scores) {
        if (!best || s.points > best->points) {
            best = &s;
        }
    }
    return best ? best->root : nullptr;
}

} // namespace drftpd
