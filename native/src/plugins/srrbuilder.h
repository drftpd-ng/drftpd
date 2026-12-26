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

#include "drftpd/plugin.h"
#include "javastream.h"
#include "master.h"
#include "pattern.h"

#include <future>

namespace drftpd {

/** Writes an SRR file on the master for releases in RAR volumes. config/plugins/srr.conf */
class SrrBuilder : public plugin::Plugin {
public:
    explicit SrrBuilder(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;
    void unload() override;

private:
    struct Settings {
        std::set<std::string> sections; // in lower case, where they are made without being asked for
        std::string directory;
        Pattern stored{""};
        int64_t storedMost, samplesMost; // bytes of a file
        int64_t delay, retryDelay;       // milliseconds
        int retries;
        bool samples;

        explicit Settings(const Properties &config); // throws std::runtime_error when it can not be used
        bool isStored(const std::string &name) const;
    };
    struct Volume {
        std::string name, blocks;
        bool recoveryRemoved;
    };
    using Sizes = std::map<std::string, int64_t>;
    using Contents = std::map<std::string, std::string, IgnoreCaseLess>;
    /** What was read of a release, for the next try to get samples that were not to be had. */
    struct Draft {
        Sizes files;
        Contents stored;
        std::vector<Volume> volumes;
        Contents samples;
        std::set<std::string> asked, done; // paths of samples
        int64_t bytes() const;
    };
    struct Result {
        enum Status { Built, SkippedNuked, SkippedRar5, NoSfv, NoRar, Retry, Kept, Failed } status;
        std::string message;
        std::string srr = {};
        size_t samples = 0;
        std::shared_ptr<Draft> draft = nullptr; // when samples are missing
        std::string text() const;
    };
    /** One release, over all tries. */
    struct Job {
        std::string directory;
        std::string target = {}; // empty until the first try
        bool isAutomatic = false;
        int64_t due = 0;
        int attempt = 0;
        // After it was written once:
        bool isWritten = false;
        size_t size = 0, samples = 0;
        uint32_t checksum = 0;
        std::shared_ptr<Draft> draft = nullptr;
        std::promise<Result> answer = {};
    };
    using JobPtr = std::shared_ptr<Job>;

    std::shared_ptr<const Settings> settings() const; // null when srr.conf is wrong
    void afterUpload(const Call &call);
    Reply command(Call &call);
    std::string targetOf(const std::string &directory, const Settings &settings) const;

    void add(JobPtr job);
    void work();
    void run(const JobPtr &job);

    /** Makes it, or makes it better, and writes it. */
    Result attempt(Job &job, const Settings &settings, bool isLast);
    static bool isAsWritten(const Job &job);
    Result write(Job &job, Result result) const;
    Result build(const std::string &directory, const Settings &settings, const std::shared_ptr<Draft> &before);
    Result read(const std::string &directory, const Settings &settings, std::shared_ptr<Draft> &draft);
    Result finish(const std::string &directory, const Settings &settings, const std::shared_ptr<Draft> &draft);
    /** What is missing, and why. */
    std::vector<std::string> readSamples(const std::string &directory, const Settings &settings, Draft &draft);
    static std::string assemble(const Draft &draft, bool withSamples);
    /** The object in the answer of the first slave that has the file and can be reached. */
    java::ValuePtr ask(const std::string &path, const std::string &command, const std::vector<std::string> &more,
                       const char *field);

    Master &_master;
    mutable std::mutex _mutex;
    std::condition_variable _wake;
    std::shared_ptr<const Settings> _settings;
    std::vector<JobPtr> _jobs;
    std::set<std::string> _pending; // directories with an automatic job
    bool _stopping = false;
    std::thread _worker;
};

} // namespace drftpd
