#!/usr/bin/python3
# This file is part of DrFTPD, Distributed FTP Daemon.
#
# DrFTPD is free software; you can redistribute it and/or
# modify it under the terms of the GNU General Public License
# as published by the Free Software Foundation; either version 2
# of the License, or (at your option) any later version.
#
# DrFTPD is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with DrFTPD; if not, write to the Free Software
# Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.

import os
import sys
import time
import json
from json import JSONDecodeError

# Click library (command line arguments)

try:
    import click
    from configparser import ConfigParser
    from datetime import datetime
except ImportError as ie:
    print('Please install missing libraries: {}'.format(ie.name))
    sys.exit(0)

assert sys.version_info >= (3, 0)

__NAME = 'dr-user-upgrade'
__AUTHOR = 'Mike--'
__VERSION = '0.1'
__LICENSE = 'Apache License 2.0'

class_replacements = {
    'org.drftpd.usermanager.encryptedjavabeans.EncryptedBeanUser':
        'org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUser',
    'org.drftpd.usermanager.javabeans.BeanUser':
        'org.drftpd.master.usermanager.javabeans.BeanUser',
    'org.drftpd.dynamicdata.Key': 'org.drftpd.common.dynamicdata.Key',
    'org.drftpd.plugins.stats.metadata.StatsUserData': 'org.drftpd.statistics.master.metadata.StatsUserData',
    'org.drftpd.commands.UserManagement': 'org.drftpd.master.commands.usermanagement.UserManagement',
    'org.drftpd.commands.request.metadata.RequestUserData': 'org.drftpd.request.master.metadata.RequestUserData',
    'org.drftpd.commands.nuke.metadata.NukeUserData': 'org.drftpd.master.commands.nuke.metadata.NukeUserData',
    'org.drftpd.util.HostMask': 'org.drftpd.common.util.HostMask',
    'org.drftpd.plugins.sitebot.UserDetails': 'org.drftpd.master.sitebot.UserDetails',
    'org.drftpd.commands.usermanagement.notes.metadata.NotesData':
        'org.drftpd.master.commands.usermanagement.notes.metadata.NotesData',
    'org.drftpd.commands.usermanagement.expireduser.metadata.ExpiredUserData':
        'org.drftpd.master.commands.usermanagement.expireduser.metadata.ExpiredUserData',
}
v4_classes = set(class_replacements.values())


class ConversionError(Exception):
    pass


def replace_class(name, what):
    if name in class_replacements:
        return class_replacements[name]
    raise ConversionError('Found unknown {}: [{}]'.format(what, name))


def convert_item(item, msg):
    """A value of the keyed map: rewrite the class of known DrFTPD objects (e.g. NotesData), keep everything else.
    An unknown class is kept as it is, as before, with a warning."""
    if isinstance(item, dict) and isinstance(item.get('@type'), str) and item['@type'].startswith('org.drftpd.') \
            and item['@type'] not in v4_classes:
        if item['@type'] in class_replacements:
            item = dict(item)
            item['@type'] = class_replacements[item['@type']]
        else:
            msg.send_message('Keeping value of unknown class [{}] as it is: 4.x may not be able to read it'.
                             format(item['@type']), msg.WARN)
    return item
group_attrs = ['groupslots', 'leechslots', 'minratio', 'maxratio']


class Messages:
    ERROR = 100
    WARN = 200
    INFO = 300
    DEBUG = 400

    def __init__(self, level=INFO, gl_logfile=None):
        self.level = level
        self.gl_logfile = gl_logfile

    # noinspection PyMethodMayBeStatic
    def hline(self, level=INFO):
        if level <= self.level:
            click.echo('{} >>'.format("-" * 60))

    def send_message(self, message, level=INFO):
        if level <= self.level:

            prepend = '[{}]'.format(time.strftime("%a %d %b %Y %T", time.gmtime()))
            if level <= self.WARN:
                prepend += '[ERROR]'
            if self.INFO > level > self.ERROR:
                prepend += '[WARN ]'
            if self.DEBUG > level > self.WARN:
                prepend += '[INFO ]'
            if level > self.INFO:
                prepend += '[DEBUG]'

            message = '{} {}'.format(prepend, message)

            click.echo(message)


def convert_user(json_data, msg):
    """Returns (v4 json, primary group, groups in the order of the file, group attributes if group admin else None).
    Raises ConversionError when the file holds something this script does not know."""
    is_gadmin = False
    prim_group = None
    user_groups = []
    user_name = None
    for key in list(json_data.keys()):
        value = json_data[key]
        msg.send_message('Key: [{}:{}]'.format(key, value), msg.DEBUG)

        # The type of user manager used
        if key == '_username':
            user_name = value
        if key == '@type':
            json_data[key] = replace_class(value, 'user manager type')

        # Hostmasks
        if key == '_hostMasks':
            new_value = []
            for entry in value:
                entry['@type'] = replace_class(entry['@type'], 'hostmask class')
                new_value.append(entry)
            json_data[key] = new_value

        # The keyedmap structure ... Serialized as @keys => [{'@type': 'org.drftpd.dynamicdata.Key',
        # '_key': 'logins', '_owner': 'org.drftpd.plugins.stats.metadata.StatsUserData'}, {'@type':
        # 'org.drftpd.dynamicdata.Key', '_key': 'maxsimup', '_owner': 'org.drftpd.commands.UserManagement'}]
        # @items': [{'@type': 'int', 'value': 1414}, {'@type': 'int', 'value': 3}]
        if key == '_data':
            if len(value['@keys']) != len(value['@items']):
                raise ConversionError('Found incorrect serialization of the KeyedMap struct, '
                                      'keys and items count do not match')
            map_keys = []
            map_items = None
            for key2 in value:
                if key2 == '@keys':
                    for key3 in value[key2]:
                        new_array_entry = {}
                        for key4 in key3:
                            if key4 == '@type':
                                new_array_entry[key4] = replace_class(key3[key4], 'key class')
                            elif key4 == '_owner':
                                new_array_entry[key4] = replace_class(key3[key4], '_owner class')
                            else:
                                new_array_entry[key4] = key3[key4]
                        map_keys.append(new_array_entry)
                elif key2 == '@items':
                    map_items = [convert_item(item, msg) for item in value[key2]]
                else:
                    raise ConversionError('Found incompatible keyedmap format as this [{}] is unsupported'.format(key2))
            json_data[key] = {'@keys': map_keys, '@items': map_items}

        if key == '_group':
            prim_group = value
            user_groups.append(value)

        # Check for additional groups
        if key == '_groups':
            for group in value:
                if group.lower() == 'gadmin':
                    is_gadmin = True
                else:
                    user_groups.append(group)

    group_data = None
    if is_gadmin:
        msg.send_message('Handling group admin part for group [{}]'.format(prim_group), msg.DEBUG)
        group_data = {}
        for i, key in enumerate(json_data['_data']['@keys']):
            value = json_data['_data']['@items'][i]
            if key['_key'] in group_attrs:
                group_data[key['_key']] = value['value'] if isinstance(value, dict) else value
                msg.send_message('[{}:{}] -> [{}]'.format(i, key['_key'], group_data[key['_key']]), msg.DEBUG)
        if len(group_data) != len(group_attrs):
            raise ConversionError('Did not find the correct number of required arguments for the group attributes '
                                  '[Found:{},Expected:{}]'.format(len(group_data), len(group_attrs)))
        group_data['admin'] = user_name
    return json_data, prim_group, user_groups, group_data


@click.command()
@click.option('--debug', '-d', required=False, default=False, is_flag=True,
              help='Enable debug output', show_default=True)
@click.option('--userdata-dir', '-u', required=True, default='userdata',
              help='The drftpd v3 json userdata base dir', show_default=True)
@click.option('--exec', '-e', required=False, default=False, is_flag=True,
              help='Actually execute space actions', show_default=True)
@click.option('--group-output-file', '-g', required=False, default='groups.properties',
              help='This file contain the input for creating all missing groups for v4', show_default=True)
def cli(**kwargs):
    debug = kwargs['debug']
    userdata = os.path.join(os.path.dirname(__file__), kwargs['userdata_dir'])
    group_output_file = kwargs['group_output_file']
    dryrun = not kwargs['exec']
    if debug:
        msg = Messages(Messages.DEBUG)
    else:
        msg = Messages()

    users_dir = os.path.join(userdata, 'users', 'javabeans')
    users_dir_backup = os.path.join(users_dir, 'backups')
    groups_dir = os.path.join(userdata, 'groups', 'javabeans')

    msg.send_message('Script started with input: userdata: [{}], dryrun: [{}]'.format(userdata, dryrun))
    msg.send_message('users_dir: {}, groups_dir: {}'.format(users_dir, groups_dir), msg.DEBUG)
    msg.send_message('Starting sanity checks', msg.DEBUG)
    if not os.path.isdir(userdata):
        msg.send_message('Userdata directory [{}] does not exist'.format(userdata))
        sys.exit(1)

    if not os.path.isdir(users_dir):
        msg.send_message('Users directory [{}] does not exist'.format(users_dir))
        sys.exit(1)

    if os.path.isdir(groups_dir):
        msg.send_message('It looks like the groups directory already exists, checking if empty'.format(groups_dir))
        if os.listdir(groups_dir):
            msg.send_message('Groups directory [{}] is not empty, it would mean we already have v4.0 based files'.
                             format(groups_dir))
            sys.exit(1)
        else:
            msg.send_message('Groups directory [{}] is empty, good'.format(groups_dir))

    if os.path.isdir(users_dir_backup):
        msg.send_message('Backup directory [{}] already exists, has the conversion already run?'.
                         format(users_dir_backup))
        sys.exit(1)

    files = os.listdir(users_dir)
    for file in files:
        if os.path.isdir(os.path.join(users_dir, file)):
            continue

        file_ext = os.path.splitext(file)[1][1:]
        msg.send_message('Found user file [{}] with extension [{}]'.format(file, file_ext), msg.DEBUG)

        # We expect only json at this point
        if file_ext.lower() != 'json':
            msg.send_message('Found a user file that does not have the json extension: [{}], something is wrong'.
                             format(file))
            msg.send_message('Note: we do not support the conversion of drftpd based xml user files')
            sys.exit(1)

        try:
            # Test if the file is valid json
            with open(os.path.join(users_dir, file), 'r') as rfile:
                data = rfile.read()

            _ignore = json.loads(data)
        except JSONDecodeError:
            msg.send_message('We are unable to read json file [{}]'.format(file))
            sys.exit(1)

    # Convert every user file in memory first: nothing is written unless all of them convert
    converted = []
    errors = []
    groups = {}
    for file in files:
        src_path = os.path.join(users_dir, file)
        if os.path.isdir(src_path):
            continue
        with open(src_path, 'r') as rfile:
            json_data = json.loads(rfile.read())
        try:
            json_data, prim_group, user_groups, group_admin = convert_user(json_data, msg)
        except ConversionError as e:
            errors.append('{}: {}'.format(file, e))
            continue
        except (KeyError, TypeError, AttributeError, IndexError) as e:
            errors.append('{}: unexpected file structure ({}: {})'.format(file, type(e).__name__, e))
            continue
        for group in user_groups:
            if group is not None and group not in groups:
                groups[group] = {}
        if group_admin is not None:
            # Save group attributes
            groups[prim_group] = group_admin
        converted.append((file, json_data))

    if errors:
        for error in errors:
            msg.send_message(error)
        msg.send_message('Nothing was converted or written: fix the files above (or add the missing classes to '
                         'class_replacements) and run the script again')
        sys.exit(1)

    if not os.path.isdir(groups_dir):
        if dryrun:
            msg.send_message('Would have created groups dir [{}]'.format(groups_dir))
        else:
            os.makedirs(groups_dir)
    if dryrun:
        msg.send_message('Would have created users backup dir [{}]'.format(users_dir_backup))
    else:
        os.makedirs(users_dir_backup)

    user_count = 0
    for file, json_data in converted:
        src_path = os.path.join(users_dir, file)
        dst_path = os.path.join(users_dir_backup, file)
        # Create a backup, then write the new user file
        if dryrun:
            msg.send_message('Would have moved {} to {} and write new json object'.format(src_path, dst_path))

        else:
            os.rename(src_path, dst_path)
            with open(src_path, 'w') as wfile:
                wfile.write(json.dumps(json_data, indent=2, separators=(', ', ':')))

        user_count += 1

    if dryrun:
        msg.send_message('We would have upgraded {} users to v4 format'.format(user_count))
    else:
        msg.send_message('We upgraded {} users to v4 format'.format(user_count))

    # Prepare groups to be created
    if dryrun:
        msg.send_message('We would have written [{}] with content:\n{}'.format(group_output_file,
                                                                               json.dumps(groups, indent=2)))
    else:
        output = ""
        i = 1
        for group in groups:
            output += "group{}={}{}".format(i, group, os.linesep)
            for groupkey in groups[group]:
                output += "group{}.{}={}{}".format(i, groupkey, groups[group][groupkey], os.linesep)

            i += 1
        with open(group_output_file, 'w') as wfile:
            wfile.write(output)
        msg.send_message('We have written [{}] file'.format(group_output_file))
        msg.send_message('Use this file as input for the java Upgrade tool to create the missing groups')


# Start the program
if __name__ == '__main__':
    cli()
