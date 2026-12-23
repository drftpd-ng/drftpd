# drftpd v3 upgrade to v4
Python script to upgrade v3 (JSON) style user files to v4 (JSON) style user files.
Also produces a groups.properties file to be run against a java tool (WIP)

# Arguments
*  -d, --debug                   Enable debug output  [default: False]
*  -u, --userdata-dir TEXT       The drftpd v3 json userdata base dir
                                [default: userdata; required]

*  -e, --exec                    Actually execute space actions  [default:
                                False]

*  -g, --group-output-file TEXT  This file contain the input for creating all
                                missing groups for v4  [default:
                                groups.properties]

*  --help                        Show this message and exit.

# What is converted
* The user files (users/javabeans/*.json) of DrFTPD 3.x: the class names change to the 4.x ones, everything else
  (password and its hash type, stats, credits, ratio, IP masks, notes, expiry date, tagline...) is kept.
* Groups: 3.x had none. Every primary and extra group of a user becomes a 4.x group; the group slots, leech slots
  and ratios of a group admin (a user in "gadmin") become those of their primary group, with that user as its admin.
* The script first converts every user file in memory. If one of them holds a class it does not know (for example
  data of a third party plugin), it lists those files and stops without writing anything, so it can be run again
  once they are fixed. The original files are kept in users/javabeans/backups.
* Files written by DrFTPD 2.x (XML) are not supported.

# Typical use:
* Copy this directory's contents to runtime/master/
* Download file to your base dir (where userdata exists)
* run in dry-run mode: python3 migrate-v3-v4.py (resolve any missing libraries)
* run in execute mode: python3 migrate-v3-v4.py -e (generates a groups.properties)
* Make executable: chmod 755 *.sh
* compile java: `./compile.sh` for Linux or `compile.bat` for Windows
* Create groups: `./run.sh` for for Linux or `run.bat` for Windows (Creates drftpd json group objects based on groups.properties)
