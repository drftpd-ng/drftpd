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
package org.drftpd.zipscript.slave.flac;

import org.drftpd.zipscript.common.flac.FlacInfo;
import org.drftpd.zipscript.common.flac.VorbisTag;
import org.jflac.FLACDecoder;
import org.jflac.metadata.Metadata;
import org.jflac.metadata.StreamInfo;
import org.jflac.metadata.VorbisComment;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * @author norox
 */
public class FlacParser {

    private final File _flacfile;

    public FlacParser(File flacfile) {
        _flacfile = flacfile;
    }

    private String getVorbisTagByName(VorbisComment vorbisComment, String key) {
        try {
            return vorbisComment.getCommentByName(key)[0];
        } catch (ArrayIndexOutOfBoundsException e) {
            return "";
        }
    }

    /**
     * The track number of a tag, which is free text: "1/12" (track and total) is common.
     *
     * @return the number the text starts with, 0 (no track) if there is none
     */
    static int parseTrack(String track) {
        String text = track.trim();
        int end = 0;
        while (end < text.length() && text.charAt(end) >= '0' && text.charAt(end) <= '9') {
            end++;
        }
        try {
            return Integer.parseInt(text.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public FlacInfo getFlacInfo() throws IOException {
        FileInputStream in = null;
        FLACDecoder decoder = null;
        Metadata[] metadata = null;
        try {
            in = new FileInputStream(_flacfile);
            decoder = new FLACDecoder(in);
            metadata = decoder.readMetadata();
        } finally {
            if (in != null) {
                in.close();
            }
        }

        if (decoder == null || metadata == null) {
            throw new IOException(_flacfile.getName() + " is not a valid FLAC file");
        }

        FlacInfo flacinfo = new FlacInfo();
        VorbisTag vorbistag = new VorbisTag();
        for (Metadata meta : metadata) {
            if (meta instanceof StreamInfo) {
                StreamInfo streamInfo = (StreamInfo) meta;
                flacinfo.setSamplerate(streamInfo.getSampleRate());
                flacinfo.setChannels(streamInfo.getChannels());
                flacinfo.setRuntime((float) streamInfo.getTotalSamples() / (float) streamInfo.getSampleRate());
            } else if (meta instanceof VorbisComment) {
                VorbisComment vorbisComment = (VorbisComment) meta;
                vorbistag.setTitle(getVorbisTagByName(vorbisComment, "Title"));
                vorbistag.setArtist(getVorbisTagByName(vorbisComment, "Artist"));
                vorbistag.setAlbum(getVorbisTagByName(vorbisComment, "Album"));
                vorbistag.setYear(getVorbisTagByName(vorbisComment, "Date"));
                vorbistag.setTrack(parseTrack(getVorbisTagByName(vorbisComment, "Track")));
                vorbistag.setGenre(getVorbisTagByName(vorbisComment, "Genre"));
            }
        }
        flacinfo.setVorbisTag(vorbistag);

        return flacinfo;
    }
}
