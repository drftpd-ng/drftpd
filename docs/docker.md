# Running DrFTPD with Docker

This guide runs a DrFTPD master and a slave with Docker Compose. The images are built for
`linux/amd64` and `linux/arm64`, so they run on a PC, a server, a Raspberry Pi (64-bit) and on most
NAS. 32-bit ARM is not supported.

## Images

The images are published on the GitHub Container Registry when a `4.*` or `5.*` tag is pushed:

| Role   | Image                                              | Version tag                                   |
|--------|----------------------------------------------------|-----------------------------------------------|
| Master | `ghcr.io/drftpd-ng/drftpd:master-latest`           | `ghcr.io/drftpd-ng/drftpd:master-<version>`   |
| Slave  | `ghcr.io/drftpd-ng/drftpd:slave-latest`            | `ghcr.io/drftpd-ng/drftpd:slave-<version>`    |

`<version>` is the release tag, for example `4.0.15` or `5.0.0-beta1`. `-latest` only moves for a final
release (a tag without `-`), so it stays on 4.x until 5.0.0 is final. A beta such as `5.0.0-beta1` only gets its
own version tag. To run 5.0 before that, use the version tag of the 5.0 release you want, for example
`master-5.0.0-beta1` and `slave-5.0.0-beta1`, and the same version on the master and on every slave.
Use a version tag if you want to control when you upgrade.
All tags are on https://github.com/drftpd-ng/drftpd/pkgs/container/drftpd.

The 5.0 images are based on Java 25 (`amazoncorretto:25`), the 4.x images on Java 17.

Docker picks the right architecture for your machine by itself.

## What is inside

- Both images run as user `drftpd` (UID 1000), not as root. Folders you mount must be writable by UID 1000.
- Master: `/home/drftpd/master`. Slave: `/home/drftpd/slave`. The working directory is that folder.
- The slave image contains `mediainfo`, there is nothing to install (`install-deps.sh` is not needed).
- Each image has a script `initconfig` that copies the default config files (the `.dist` files) into
  `config/` without overwriting files that exist. The master script also creates `config/drftpd.key`
  if it is missing (keystore password `drftpd`, the default in the `.dist` files).
- Default Java memory: master `-Xms3G -Xmx3G`, slave `-Xms1G -Xmx1G`. Change it with the environment
  variable `JAVA_TOOL_OPTIONS` (this replaces the whole default value, so copy the other options from
  the [Dockerfile](../Dockerfile)).

## Volumes

| Image  | Path in the container                 | Content                                              |
|--------|---------------------------------------|------------------------------------------------------|
| Master | `/home/drftpd/master/config`          | config files and `drftpd.key`                        |
| Master | `/home/drftpd/master/userdata`        | users, groups, virtual file system, search index     |
| Master | `/home/drftpd/master/index.bkp`       | backup of the search index                           |
| Master | `/home/drftpd/master/logs`            | logs                                                 |
| Slave  | `/home/drftpd/slave/config`           | config files and `drftpd.key`                        |
| Slave  | `/home/drftpd/slave/site`             | the files of your site                               |
| Slave  | `/home/drftpd/slave/logs`             | logs                                                 |

Back up `userdata` and `config` of the master. The files of the site live on the slaves.
Keep the `site` folder of a slave on the disk that should hold the files.

## Ports

| Port                | Where  | Setting                                                | Needed for                         |
|---------------------|--------|--------------------------------------------------------|------------------------------------|
| 2121/tcp            | master | `master.port` in `master.conf`                         | FTP control connection             |
| 50000-50100/tcp     | master | `pasv_ports` in `perms.conf`                           | passive data (listings)            |
| 30000-30100/tcp     | slave  | `slave.portfrom` and `slave.portto` in `slave.conf`    | passive data (transfers)           |
| 1099/tcp            | master | `master.bindport` in `master.conf` and `slave.conf`    | slave to master, only if the slave is on another host |

The port ranges above are examples. The range you publish must be the range you set in the config.
Keep the ranges small, Docker creates a rule for every published port.

## Example

Files: [docker/docker-compose.example.yml](../docker/docker-compose.example.yml). Copy it to an empty
folder as `docker-compose.yml`. It starts a master and a slave on a private network
(`172.30.77.0/24`, change it if it is already used on your host). The slave has a fixed address on
that network, which you need for `ADDMASK` below.

```yaml
# Example for one master and one slave on the same host. See docs/docker.md.
# To pin a version, use an exact release tag instead of master-latest and slave-latest, for example
# master-4.0.15 and slave-4.0.15, or master-5.0.0-beta1 and slave-5.0.0-beta1 once 5.0 betas are out.
services:
  drftpd-master:
    image: ghcr.io/drftpd-ng/drftpd:master-latest
    restart: unless-stopped
    # The image default is -Xms3G -Xmx3G. Uncomment and lower it on a small NAS.
    #environment:
    #  - JAVA_TOOL_OPTIONS=-Djdk.tls.acknowledgeCloseNotify=true -Xms1G -Xmx1G -XX:+UseG1GC -Dlog4j.configurationFile=config/log4j2-master.xml
    ports:
      - "2121:2121/tcp"          # FTP control connection (master.port)
      - "50000-50100:50000-50100/tcp"  # passive ports of the master (pasv_ports in perms.conf)
      #- "1099:1099/tcp"         # slave connections (master.bindport), only for slaves on other hosts
    # UID 1000 must be able to write to these folders.
    volumes:
      - ./data/master/config:/home/drftpd/master/config
      - ./data/master/index.bkp:/home/drftpd/master/index.bkp
      - ./data/master/logs:/home/drftpd/master/logs
      - ./data/master/userdata:/home/drftpd/master/userdata
    networks:
      drftpd:
        ipv4_address: 172.30.77.2

  drftpd-slave:
    image: ghcr.io/drftpd-ng/drftpd:slave-latest
    restart: unless-stopped
    depends_on:
      - drftpd-master
    # The image default is -Xms1G -Xmx1G.
    #environment:
    #  - JAVA_TOOL_OPTIONS=-Djdk.tls.acknowledgeCloseNotify=true -Xms512M -Xmx512M -XX:+UseG1GC -Dlog4j.configurationFile=config/log4j2-slave.xml
    ports:
      - "30000-30100:30000-30100/tcp"  # passive ports of the slave (slave.portfrom/slave.portto in slave.conf)
    # UID 1000 must be able to write to these folders.
    volumes:
      - ./data/slave/config:/home/drftpd/slave/config
      - ./data/slave/logs:/home/drftpd/slave/logs
      - ./data/slave/site:/home/drftpd/slave/site
    networks:
      drftpd:
        ipv4_address: 172.30.77.3

networks:
  drftpd:
    ipam:
      config:
        - subnet: 172.30.77.0/24
```

## First start

1. Create the folders and give them to UID 1000:

   ```sh
   mkdir -p data/master/config data/master/index.bkp data/master/logs data/master/userdata
   mkdir -p data/slave/config data/slave/logs data/slave/site
   sudo chown -R 1000:1000 data
   ```

2. Fill the config folders with the default files (this does not start the servers):

   ```sh
   docker compose run --rm --no-deps --entrypoint ./initconfig drftpd-master
   docker compose run --rm --no-deps --entrypoint ./initconfig drftpd-slave
   ```

3. Create the `.conf` files you need. Like in a normal installation, a `.dist` file is only used as a
   template:

   ```sh
   cp data/master/config/master.conf.dist data/master/config/master.conf
   cp data/slave/config/slave.conf.dist data/slave/config/slave.conf
   cp data/master/config/perms.conf.dist data/master/config/perms.conf
   ```

   Edit them:

   - `data/slave/config/slave.conf`: `master.host=drftpd-master` (the service name),
     `slave.name=` (any name, for example `slave1`), `slave.portfrom=30000` and `slave.portto=30100`
     (remove the `#`).
   - `data/master/config/perms.conf`: `pasv_ports 50000-50100` (remove the `#`) and
     `pasv_addr` as described in the next section.

4. Give the slave the key of the master. Both sides must use the same `drftpd.key`:

   ```sh
   cp data/master/config/drftpd.key data/slave/config/drftpd.key
   sudo chown 1000:1000 data/slave/config/drftpd.key
   ```

   The key made by `initconfig` uses the password `drftpd`, the default in the `.dist` files, so you do not
   need to change anything for it to work. For a key with another password, create it with
   `genkey.sh` (see the README, on a machine with Java) and put the password in `master.conf` and `slave.conf`
   as described there.

5. Start everything:

   ```sh
   docker compose up -d
   docker compose logs -f
   ```

6. The first start creates the user `drftpd`, which may only log in from `127.0.0.1`. Allow the address
   you connect from instead, once, with the master stopped. A client on the Docker host itself reaches
   the master through the gateway of the network (`172.30.77.1` in the example), which is what the
   command below allows; a client on another machine keeps its own address, so use that address (or a
   mask such as `192.168.1.*`) instead:

   ```sh
   docker compose stop drftpd-master
   sed -i 's/"_hostMask" *: *"127.0.0.1"/"_hostMask":"172.30.77.1"/' data/master/userdata/users/javabeans/drftpd.json
   docker compose start drftpd-master
   ```

   Then connect with an FTP client with TLS to your host, port 2121, user `drftpd`, password `drftpd`.
   **Change this password and the user right away** (`SITE PASSWD`, `SITE ADDUSER`, see
   [commands.txt](commands.txt)).

7. Add the slave. The name is the `slave.name` of `slave.conf`. The mask is the address the master sees
   for the slave, `172.30.77.3` in the example:

   ```
   SITE ADDSLAVE slave1
   SITE SLAVE slave1 ADDMASK *@172.30.77.3
   ```

   The slave was probably refused before the mask existed. Restart it with `docker compose restart drftpd-slave`
   and check with `SITE SLAVES` that it is online.

If `master.conf` or `slave.conf` is changed later, restart the container: `docker compose restart <service>`.

## Passive mode and NAT

In passive mode the server tells the client an address and a port to connect to. Inside Docker the
server only knows its container address (`172.30.77.x`), which the client cannot reach. You must give the
address that clients use to reach your host: your public IP or DNS name if you connect from the internet, or the LAN
address of the NAS if you connect from the LAN.

- Transfers from a slave: the master reports the address from which the slave connected to it (or
  `bind.data.ip` of `slave.conf`, if you set it: inside Docker that is a container address too). In the
  example that is `172.30.77.3`. Set the real one on the master:

  ```
  SITE SLAVE slave1 SET pasv_addr 203.0.113.10
  ```

- Listings and other data sent by the master: set `pasv_addr 203.0.113.10` in `perms.conf` of the master
  and restart it.

Then on your router or firewall forward the published ports (2121, the master passive range and the slave
passive range) to the host. The ports must be the same inside and outside: publish `30000-30100` as
`30000-30100`, not to other port numbers, because the port the slave listens on is the one the client is told.

## A slave on another host

1. On the master host publish port 1099 (remove the `#` in the example), and open it in the firewall to the
   slave only.
2. On the slave host use a compose file with only the `drftpd-slave` service (without `depends_on`, and
   with no fixed address if you do not use the private network).
3. In `slave.conf` of that slave: `master.host=` the address of the master host, `master.bindport=1099`,
   a unique `slave.name`, and the same `drftpd.key` as the master.
4. On the master: `SITE ADDSLAVE <name>` and `SITE SLAVE <name> ADDMASK *@<ip of the slave host as the master sees it>`.
   The slave does not connect through the Docker network here, so this is the public or LAN address of the
   slave host (or the router, if the slave is behind NAT).
5. Set `pasv_addr` for that slave (see above) to the address clients use to reach the slave host, and
   publish its passive range.

Slaves on other hosts only reach the master through port 1099. Use TLS (the default) and do not expose that port to
everyone.

## Upgrading

```sh
docker compose pull
docker compose up -d
```

If you use a version tag, change the tag in `docker-compose.yml` first. Your data and config are in the
volumes, so they stay. New `.dist` files and new options are not added to your `.conf` files: run
`initconfig` again (step 2, it does not overwrite) to get the new `.dist` files, compare them with your
`.conf` files, and read `UPGRADING.txt` and `MAJORCHANGES.txt` of the release before you upgrade. Update the
master and the slaves to the same version.

## NAS

QNAP Container Station and Synology Container Manager can run these images. Use a model with an `x86_64` (amd64)
or 64-bit ARM (`aarch64`, arm64) CPU. Older ARM models with a 32-bit CPU cannot run them.

- Create the `data` folders on a shared folder and make them writable for UID 1000 (over SSH:
  `chown -R 1000:1000 <folder>`).
- Both tools can import a compose file: in Synology Container Manager use "Project" and in QNAP Container
  Station use "Applications" (create). Use the compose file from this guide with the absolute paths of your shared
  folders in `volumes`.
- Check the free memory. The master default is 3 GB of heap, set a lower `JAVA_TOOL_OPTIONS` (see the comment in the
  example) if the NAS has little RAM.
- If a port of the example is already used on the NAS, publish another host port for the FTP control port
  (for example `"2122:2121/tcp"`) and use that one in your FTP client. Do not do this for the passive ports,
  they must be the same inside and outside.
- Forward the published ports on the router and set `pasv_addr` as described above.
