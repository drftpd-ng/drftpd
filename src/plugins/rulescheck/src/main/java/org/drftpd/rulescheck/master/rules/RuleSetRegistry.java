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
package org.drftpd.rulescheck.master.rules;

import org.drftpd.rulescheck.master.rules.RegexBudget.NoResultException;

import java.util.ArrayList;
import java.util.List;

/**
 * The active rule sets, in the order of rulescheck.conf. Immutable: a reload makes a new one.
 */
public final class RuleSetRegistry {

    public static final RuleSetRegistry EMPTY = new RuleSetRegistry(List.of());

    /**
     * One ruleset.N line.
     *
     * @param file    the file name
     * @param ruleSet the rule set in use, null if there is none
     * @param error   why the file was rejected at the last load, null if it was not. With a rule set, that rule set is
     *                the last good version of the file
     */
    public record Slot(String file, RuleSet ruleSet, RuleFileException error) {
    }

    public interface Source {
        RuleSet load(String file) throws RuleFileException;
    }

    private final List<Slot> _slots;

    private RuleSetRegistry(List<Slot> slots) {
        _slots = List.copyOf(slots);
    }

    /** Loads the files. A rejected file keeps the version this registry has of it */
    public RuleSetRegistry reload(List<String> files, Source source) {
        List<Slot> slots = new ArrayList<>();
        for (String file : files) {
            try {
                slots.add(new Slot(file, source.load(file), null));
            } catch (RuleFileException e) {
                RuleSet lastGood = _slots.stream().filter(s -> s.file().equals(file)).map(Slot::ruleSet)
                        .filter(r -> r != null).findFirst().orElse(null);
                slots.add(new Slot(file, lastGood, e));
            }
        }
        return new RuleSetRegistry(slots);
    }

    public List<Slot> getSlots() {
        return _slots;
    }

    /**
     * @return the first rule set bound to the directory, null if there is none
     * @throws NoResultException if a binding could not be evaluated: a later rule set must not take its place
     */
    public RuleSet find(String directory, RegexBudget regex) throws NoResultException {
        for (Slot slot : _slots) {
            if (slot.ruleSet() != null && slot.ruleSet().isBoundTo(directory, regex)) {
                return slot.ruleSet();
            }
        }
        return null;
    }
}
