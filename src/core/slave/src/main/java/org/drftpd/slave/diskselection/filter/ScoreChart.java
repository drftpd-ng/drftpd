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

package org.drftpd.slave.diskselection.filter;

import org.drftpd.slave.vfs.Root;
import org.drftpd.slave.vfs.RootCollection;

import java.util.ArrayList;

/**
 * Keep RootScore organized
 *
 * @author fr0w
 * @version $Id$
 */
public class ScoreChart {

    private final RootCollection _rootCollection;

    private final ArrayList<RootScore> _scoreList;

    /**
     * Creates the ArrayList<RootScore>
     *
     * @param rootCollection
     */
    public ScoreChart(RootCollection rootCollection) {
        _rootCollection = rootCollection;
        _scoreList = new ArrayList<>();

        for (Root root : _rootCollection.getRootList()) {
            _scoreList.add(new RootScore(root, 0));
        }
    }

    /**
     * @param root
     * @return {@code root} score, 0 if it was removed from the chart.
     */
    public long getRootScore(Root root) {
        RootScore rootScore = getRootScoreObject(root);
        return rootScore == null ? 0 : rootScore.getScore();
    }

    /**
     * @return ArrayList<RootScore>
     */
    public ArrayList<RootScore> getScoreList() {
        return _scoreList;
    }

    /**
     * Adds <code>score</code> to {@code root}. A root that an earlier filter removed stays removed.
     *
     * @param root
     * @param score
     */
    public void addScore(Root root, long score) {
        RootScore rootScore = getRootScoreObject(root);
        if (rootScore != null) {
            rootScore.addScore(score);
        }
    }

    /**
     * Removes {@code root} from the ScoreChart.
     *
     * @param root
     */
    public void removeFromChart(Root root) {
        _scoreList.remove(getRootScoreObject(root));
    }

    /**
     * Iterates thought the ScoreChart and trying to match {@code root}
     *
     * @param root
     * @return the score of {@code root}, null if it was removed from the chart
     */
    public RootScore getRootScoreObject(Root root) {
        if (root == null) {
            throw new IllegalArgumentException("Argument to getRootScoreObject() cannot be null");
        }

        for (RootScore rootScore : _scoreList) {
            Root o = rootScore.getRoot();
            if (o.equals(root))
                return rootScore;
        }
        return null;
    }

    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(getClass().getName() + '[');

        for (int i = 0; i < _scoreList.size(); i++) {
            RootScore rs = _scoreList.get(i);
            sb.append(rs.getRoot().toString() + '=' + rs.getScore());

            if (i + 1 != _scoreList.size()) {
                sb.append(',');
            }
        }

        sb.append(']');

        return sb.toString();
    }

    public static class RootScore {

        private final Root _root;

        private long _score;

        public RootScore(Root root, long score) {
            _root = root;
            _score = score;
        }

        public void addScore(long score) {
            _score += score;
        }

        public long getScore() {
            return _score;
        }

        public Root getRoot() {
            return _root;
        }
    }
}
