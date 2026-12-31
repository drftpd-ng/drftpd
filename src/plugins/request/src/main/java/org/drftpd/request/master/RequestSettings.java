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
package org.drftpd.request.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.util.Bytes;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.permissions.Permission;
import org.drftpd.master.util.SimpleDatePattern;

import java.util.*;
import java.util.regex.Pattern;

public class RequestSettings {

    private static final Logger logger = LogManager.getLogger(RequestSettings.class);

    private static RequestSettings ref;

    private String _requestPath;
    private boolean _createRequestPath;

    private String _requestFilledPrefix;
    private String _requestPrefix;
    private String _requestDateFormat;

    // Request weekly allotment
    private int _requestWeekMax;
    private Permission _requestWeekExempt;

    private boolean _RequestDecreaseWeekReqs;

    private List<Pattern> _requestDenyRegex;

    static final String FILL_MIN_SIZE_KEY = "reqfilled.minsize";
    static final long DEFAULT_FILL_MIN_SIZE = 1024L * 1024L;
    static final long FILL_MIN_SIZE_MAX = 1024L * 1024L * 1024L * 1024L;
    // Digits (at most 16, so the value stays exact before the cap) and an optional unit
    private static final Pattern FILL_MIN_SIZE_FORMAT = Pattern.compile("[0-9]{1,16}(?:[KMGTPE]I?)?B?", Pattern.CASE_INSENSITIVE);

    // Smallest total size a request directory must have to be filled
    private long _requestFillMinSize = DEFAULT_FILL_MIN_SIZE;
    // Last invalid reqfilled.minsize that was warned about, null if the last value read was valid.
    // reload() runs once per Request command instance on every reload event, this keeps that to
    // one warning; a different invalid value warns again.
    private String _warnedFillMinSize;

    static final String FILL_CREDIT_KEY = "reqfilled.credit";
    static final RequestFill.CreditMode DEFAULT_FILL_CREDIT = RequestFill.CreditMode.UPLOADERS;

    // Who gets REQUESTSFILLED when a request is filled
    private RequestFill.CreditMode _requestFillCredit = DEFAULT_FILL_CREDIT;
    // Last invalid reqfilled.credit that was warned about, see _warnedFillMinSize
    private String _warnedFillCredit;

    private RequestSettings() {
        // Set defaults (just in case)
        _requestDenyRegex = new ArrayList<>();

        reload();
    }

    /**
     * For tests: settings read from p instead of config/plugins/request.conf
     */
    RequestSettings(Properties p) {
        _requestDenyRegex = new ArrayList<>();
        reload(p);
    }

    public static synchronized RequestSettings getSettings() {
        if (ref == null) {
            // it's ok, we can call this constructor
            ref = new RequestSettings();
        }
        return ref;
    }

    /**
     * Reads 'config/plugins/request.conf'
     */
    public void reload() {
        logger.debug("Loading configuration");
        reload(ConfigLoader.loadPluginConfig("request.conf"));
    }

    synchronized void reload(Properties p) {

        _requestPath = p.getProperty("request.dirpath", "/REQUESTS/");
        _createRequestPath = Boolean.parseBoolean(p.getProperty("request.createpath", "false"));
        logger.debug("Request path set to {}. Path creation is {}", _requestPath, _createRequestPath ? "enabled" : "disabled");

        _requestPrefix = p.getProperty("request.prefix", "REQUEST-by.");
        _requestFilledPrefix = p.getProperty("reqfilled.prefix", "FILLED-for.");
        _requestDateFormat = p.getProperty("request.dateformat", "yyyy-MM-dd @ HH:mm");
        // Test the date format:
        try {
            SimpleDatePattern.of(_requestDateFormat);
        } catch(Exception e) {
            logger.error("Request Date Format {} is invalid, reverting to default", _requestDateFormat, e);
            _requestDateFormat = "yyyy-MM-dd @ HH:mm";
        }
        logger.debug("Request prefix: {}, Filled prefix: {}, Date format: {}", _requestPrefix, _requestFilledPrefix, _requestDateFormat);

        _requestWeekMax = Integer.parseInt(p.getProperty("request.weekmax", "0"));
        _requestWeekExempt = new Permission(p.getProperty("request.weekexempt", ""));
        logger.debug("Request weekly max: {}, Exempt: {}", _requestWeekMax, _requestWeekExempt);

        _RequestDecreaseWeekReqs = Boolean.parseBoolean(p.getProperty("request.weekdecrease", "false"));

        String fillMinSize = p.getProperty(FILL_MIN_SIZE_KEY);
        long minSize = readFillMinSize(fillMinSize);
        if (minSize < 0) {
            if (!fillMinSize.equals(_warnedFillMinSize)) {
                warnFillMinSize(fillMinSize);
                _warnedFillMinSize = fillMinSize;
            }
            minSize = DEFAULT_FILL_MIN_SIZE;
        } else {
            _warnedFillMinSize = null;
        }
        _requestFillMinSize = minSize;
        logger.debug("Minimum size of a filled request: {} bytes", _requestFillMinSize);

        String fillCredit = p.getProperty(FILL_CREDIT_KEY);
        RequestFill.CreditMode credit = readFillCredit(fillCredit);
        if (credit == null) {
            if (!fillCredit.equals(_warnedFillCredit)) {
                warnFillCredit(fillCredit);
                _warnedFillCredit = fillCredit;
            }
            credit = DEFAULT_FILL_CREDIT;
        } else {
            _warnedFillCredit = null;
        }
        _requestFillCredit = credit;
        logger.debug("Filled requests are credited to: {}", _requestFillCredit);

        int i = 1;
        String regex;
        List<Pattern> requestDenyRegex = new ArrayList<>();
        while ((regex = p.getProperty("request.deny." + i)) != null) {
            requestDenyRegex.add(Pattern.compile(regex, Pattern.CASE_INSENSITIVE));
            i++;
        }
        _requestDenyRegex = requestDenyRegex;
        logger.debug("Denied regular expressions in requests has been set to: {}", Arrays.toString(_requestDenyRegex.toArray()));
    }

    /**
     * @param value the configured value of reqfilled.minsize, null if not set
     * @return the size in bytes, or the default if value is not set. Only digits with an optional
     * unit of {@link Bytes#parseBytes} (K, M, G, T, P, E, with optional i and B, or just B) are read;
     * anything else (decimals, exponents, hex, Infinity, signs) or a size outside 1 byte to
     * FILL_MIN_SIZE_MAX is logged and replaced by the default, never by a smaller limit
     */
    static long parseFillMinSize(String value) {
        long size = readFillMinSize(value);
        if (size < 0) {
            warnFillMinSize(value);
            return DEFAULT_FILL_MIN_SIZE;
        }
        return size;
    }

    /**
     * @return the size in bytes, the default if value is null, or -1 if value is invalid (see
     * {@link #parseFillMinSize}); nothing is logged
     */
    private static long readFillMinSize(String value) {
        if (value == null) {
            return DEFAULT_FILL_MIN_SIZE;
        }
        long size = -1;
        String v = value.trim();
        if (FILL_MIN_SIZE_FORMAT.matcher(v).matches()) {
            try {
                size = Bytes.parseBytes(v);
            } catch (RuntimeException e) {
                size = -1;
            }
        }
        return size < 1 || size > FILL_MIN_SIZE_MAX ? -1 : size;
    }

    private static void warnFillMinSize(String value) {
        logger.warn("Invalid value '{}' for {} in request.conf, it must be digits with an optional unit (such as 500KiB, 10MiB, 1GB), "
                        + "from 1 byte to 1TiB, using the default of {} bytes",
                value, FILL_MIN_SIZE_KEY, DEFAULT_FILL_MIN_SIZE);
    }

    /**
     * @param value the configured value of reqfilled.credit, null if not set
     * @return UPLOADERS or RUNNER (case insensitive, surrounding spaces ignored); the default (UPLOADERS)
     * if value is not set or blank; for any other value a warning naming reqfilled.credit is logged and
     * the default is used
     */
    static RequestFill.CreditMode parseFillCredit(String value) {
        RequestFill.CreditMode credit = readFillCredit(value);
        if (credit == null) {
            warnFillCredit(value);
            return DEFAULT_FILL_CREDIT;
        }
        return credit;
    }

    /**
     * @return the mode, the default if value is null or blank, or null if value is invalid; nothing is logged
     */
    private static RequestFill.CreditMode readFillCredit(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_FILL_CREDIT;
        }
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "uploaders":
                return RequestFill.CreditMode.UPLOADERS;
            case "runner":
                return RequestFill.CreditMode.RUNNER;
            default:
                return null;
        }
    }

    private static void warnFillCredit(String value) {
        logger.warn("Invalid value '{}' for {} in request.conf, it must be uploaders or runner, using {}",
                value, FILL_CREDIT_KEY, DEFAULT_FILL_CREDIT.name().toLowerCase(Locale.ROOT));
    }

    RequestFill.CreditMode getRequestFillCredit() {
        return _requestFillCredit;
    }

    public long getRequestFillMinSize() {
        return _requestFillMinSize;
    }

    public String getRequestPath() {
        return _requestPath;
    }

    public boolean getCreateRequestPath() {
        return _createRequestPath;
    }

    public String getRequestPrefix() {
        return _requestPrefix;
    }

    public String getRequestFilledPrefix() {
        return _requestFilledPrefix;
    }

    public String getRequestDateFormat() {
        return _requestDateFormat;
    }

    public List<Pattern> getRequestDenyRegex() {
        return _requestDenyRegex;
    }

    public int getRequestWeekMax() {
        return _requestWeekMax;
    }

    public Permission getRequestWeekExempt() {
        return _requestWeekExempt;
    }

    public boolean getRequestDecreaseWeekReqs() {
        return _RequestDecreaseWeekReqs;
    }
}
