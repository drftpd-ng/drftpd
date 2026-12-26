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

#include "master.h"

#include <future>
#include <list>
#include <set>

namespace drftpd {

/**
 * Copies files from slave to slave, for SITE ADDJOB and for other plugins. config/plugins/jobs.conf
 * A job waits until a slave that has the file and one that shall get it are online and not too busy.
 */
class Jobs : public plugin::Plugin {
public:
    struct Job {
        int64_t index = 0; // from 1
        Vfs::Ref file;     // the job follows it when it is moved, and ends when it is deleted
        std::set<std::string> destinations;
        int copies = 1, priority = 0; // on how many of the destinations it shall be; the highest priority goes first

        // when it is running
        std::string source, target;
        std::shared_ptr<SlaveTransfer> sending, receiving;
        int64_t notBefore = 0; // after an error
        bool isStopped = false;
        bool isRunning() const { return !source.empty(); }
    };

    explicit Jobs(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;
    void unload() override;

    /**
     * When enough destinations have the file, all other copies are deleted. Returns the index of the job. Throws
     * std::invalid_argument when there are fewer destinations than copies, and VfsError when there is no such file.
     */
    int64_t add(const std::string &path, const std::set<std::string> &destinations, int priority, int copies);
    std::vector<Job> all() const; // sorted by index
    /** How many of these are not done yet. */
    size_t count(const std::set<int64_t> &indexes) const;
    /** Ends a transfer that is running, too. */
    void stop(int64_t index);

private:
    using JobPtr = std::shared_ptr<Job>;
    enum class Outcome { Copied, TargetFailed, SourceFailed, TargetHasFile, SourceHasNoFile };

    void startWorker();
    /** Runs jobs, one after the other, until none can run. */
    void work();
    /** The next job that can run, with its slaves; those that are done are taken from the list. */
    JobPtr next(std::vector<JobPtr> &done);
    /** Deletes the copies that are too many. */
    void finish(const Job &job);
    /** Whether the target has the file afterwards. */
    bool copy(Job &job);
    Outcome transfer(Job &job, const std::string &path, int64_t &checksum);
    bool hasSameFile(const Slave &slave, const std::string &path, int64_t checksum) const;

    std::string text(const Job &job) const;
    Reply addJob(Call &call);
    Reply listJobs(Call &call, bool onlyRunning) const;
    Reply removeJobs(Call &call);

    Master &_master;
    mutable std::mutex _mutex;
    std::list<JobPtr> _jobs; // in the order in which they run
    int64_t _lastIndex = 0;
    bool _isStopped = false, _isEnding = false;
    bool _comparesChecksums = true, _encrypts = true;
    int64_t _interval = 0, _nextStart = 0; // milliseconds
    std::list<std::future<void>> _workers;
};

} // namespace drftpd
