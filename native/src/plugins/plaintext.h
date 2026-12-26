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

#include <string>
#include <string_view>

/** Text of the web for names and for IRC: without accents, tags and anything that is not ASCII. */
namespace drftpd {

/** "Amelie" for "Amélie". Other characters are left out, or replaced. */
std::string withoutAccents(std::string_view text, const std::string &replacement = "");
/** With the characters that &amp;, &eacute; or &#233; stand for, in HTML or XML. */
std::string withoutEntities(const std::string &html);
/** What a piece of HTML says, on one line. */
std::string textOfHtml(const std::string &html);

} // namespace drftpd
