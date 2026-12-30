<img src="https://teamcity.jetbrains.com/app/rest/builds/buildType:(id:OpenSourceProjects_Peergos_Build)/statusIcon"></a>

![Peergos Logo](https://peergos.org/theme/img/peergos/logo-main.svg)

Peergos
========

Peergos is building the next web - the private web, where end users are in control. Imagine web apps being secure by default and unable to track you. Imagine being able to control exactly what personal data each web app can see. Imagine never having to log in to an app ever again. You own your data and decide where it is stored and who can see it. At Peergos, we believe that privacy is a fundamental human right and we want to make it easy for everyone to interact online in ways that respect this right.

The foundation of Peergos is a peer-to-peer encrypted global filesystem with fine-grained access control designed to be resistant to surveillance of data content or friendship graphs. It has a secure messenger, an encrypted email client and bridge, and a totally private and secure social network, where users are in control of who sees what (executed cryptographically). Our motto at Peergos is, "Control your data, control your destiny."

The name Peergos comes from the Greek word Πύργος (Pyrgos), which means stronghold or tower, but phonetically spelt with the nice connection to being peer-to-peer. Pronunciation: peer-goss (as in gossip).

Screenshots
----
![Drive](/assets/images.jpg)

See more screenshots in the web-ui repository [https://github.com/Peergos/web-ui](https://github.com/Peergos/web-ui).

Try it now!
----
Want to try it out now? Here's a read-only secret link [to a folder](https://peergos.net/secret/z59vuwzfFDovgun2sU9YF8LqJRVXaoVR39XAkvRR6sNp7CJnseecHhV/3647803968#oqmlU2vyq0Fe);

Sign-up
----
We run a paid server at https://peergos.net/. 

Tech book
---------
You can read more detail about our features and architecture in our [tech book](https://book.peergos.org).

Recent progress
---------
To see recent developments read the latest [release notes](https://peergos.net/public/peergos/releases) or see our [web-ui repo releases](https://github.com/Peergos/web-ui/releases).

Media
---------
The slides of a talk introducing Peergos are [here](https://speakerdeck.com/ianopolous/peergos-architecture) 

Deep dive at IPFS Camp 2024

[![IPFS Camp 2024](https://img.youtube.com/vi/yDU4GHsEo34/0.jpg)](https://www.youtube.com/watch?v=yDU4GHsEo34)

Deep dive at Devstaff Crete:

[![Deep dive](https://img.youtube.com/vi/Po_fdZYcfXo/0.jpg)](https://www.youtube.com/watch?v=Po_fdZYcfXo)

Overview at IPFS Thing:

[![Overview](https://img.youtube.com/vi/g1vzoZjG9Zo/0.jpg)](https://www.youtube.com/watch?v=g1vzoZjG9Zo)

[![Architecture details](https://img.youtube.com/vi/HVyrVUI2-RA/0.jpg)](https://www.youtube.com/watch?v=HVyrVUI2-RA)

Applications on Peergos:

[![Overview](https://img.youtube.com/vi/3i1TtknNw2E/0.jpg)](https://www.youtube.com/watch?v=3i1TtknNw2E)

[![A better web: secure, private p2p apps with user owned data and identity](https://img.youtube.com/vi/mSElk2jcFqY/0.jpg)](https://www.youtube.com/watch?v=mSElk2jcFqY)

Applications deep dive:

[![Overview](https://img.youtube.com/vi/oberD75GU8I/0.jpg)](https://www.youtube.com/watch?v=oberD75GU8I)


Architecture talk at IPFS Lab Day:

[![Architecture Talk](https://img.youtube.com/vi/h54pShffxvI/0.jpg)](https://www.youtube.com/watch?v=h54pShffxvI)

Introduction and 2020 update:

[![Introduction and 2020 update](https://img.youtube.com/vi/oXMqYDLKWPc/0.jpg)](https://www.youtube.com/watch?v=oXMqYDLKWPc)

Introduction:

[![Introduction](https://img.youtube.com/vi/dCLboQDlzds/0.jpg)](https://www.youtube.com/watch?v=dCLboQDlzds)


Support
-------
If you would like to support Peergos development, then please make a 

[recurring donation less than 100 EUR per week](https://liberapay.com/peergos)

or a 

[larger or one off donation](https://donorbox.org/peergos). 

Audits
-----
### 2024
https://peergos.org/posts/security-audit-2024

### 2019
https://peergos.org/posts/security-audit

### All audit reports
https://github.com/Peergos/Peergos/tree/master/audits

Chat room
---------
There is a public chat room for Peergos on [Matrix](https://matrix.to/#/#peergos-chat:matrix.org).

Peergos aims
------------
 - Allow individuals to securely and privately store files in a peer to peer network which has no central node and is generally difficult to disrupt or surveil
 - Allow secure sharing of files with other users of the network without visible meta-data (who shares with who)
 - Allow web apps to be loaded and run directly from Peergos in a sandbox that prevents data exfiltration and with user granted permissions
 - Have a beautiful user interface that any computer or mobile user can understand
 - Be independent of the central TLS Certificate Authority trust architecture
 - Be self-hostable - A user should be able to easily run Peergos on a machine in their home and get their own Peergos storage space, and social communication platform from it. 
 - Have a secure web interface

Project anti-aims
-----------------
 - Peergos does not provide anonymity, yet. Anonymity can be achieved by creating and only ever accessing a User account over Tor

Architecture
------------
1.0 Layers of architecture
 - 1: Peer-to-peer and data layer - [IPFS](https://ipfs.io) provides the data storage, routing and retrieval. A User must have at least one Peergos instance storing their data for it to be available. 
 - 2: Authorization Layer - a key pair controls who is able to modify parts of the file system (every write is signed)
 - 3: Data storage - controlled by a given public key there is a [merkle-champ](https://en.wikipedia.org/wiki/Hash_array_mapped_trie) of encrypted chunks under random labels, without any cross links visible to the server (the server can't deduce the size of files)
 - 4: Encryption - Strong encryption is done on the user's machine using [TweetNaCl](http://tweetnacl.cr.yp.to/), with each 5MiB chunk of a file being encrypted independently. 
 - 5: Social layer implementing the concept of following or being friends with another user, without exposing the friend network to anyone.
 - 6: Sharing - Secure cryptographic sharing of files with friends.

2.0 Language
 - The IPFS layer is coded in Java - we have a minimal ipfs implementation - [Nabu](https://github.com/peergos/nabu)
 - The Peergos server is coded to run on JVM to get portability and speed, predominantly Java
 - The web interface is mostly coded in Java and cross compiled to JavaScript, with the exception of the Tweetnacl and scrypt libraries, and a small amount of GUI code in JS for Vue.js. 
 - Apps are written in HTML5

3.0 Nodes
 - There is a pki node which ensures unique usernames using a structure similar to certificate transparency. This data is mirrored on every peergos server. 
 - A new node contacts any public Peergos server to join the network

4.0 Trust
 - New versions of the software will be delivered through Peergos itself. (Able to be turned off by the user if desired)
 - A user who trusts a public Peergos server (and the SSL Certificate authority chain) can use the web interface over TLS
 - A less trusting user can run a Peergos server/proxy on their own machine and use the web interface over localhost
 - A more paranoid user can run a Peergos server on their own machine and use the CLI or the fuse/webdav binding
 - Servers are trustless - your data and metadata cannot be exposed even if your server is compromised (assuming your client is not compromised)
 - IPFS itself is not trusted and all data stored or retrieved from it is self-certifying. 
 - The data store (which may not be ipfs directly, but S3 compatible service for example) is also not trusted

4.0 Logging in
 - A user's username is used along with a random salt and the hash of their password and run through scrypt (with parameters 17, 8, 1, 96, though users can choose harder parameters if desired) to generate a symmetric key and a signing keypair. The signing keypair is then used to auth and retrieve encrypted login data. This login data is then decrypted using the symmetric key to obtain the identity key pair, social keypair and root directory capability. This means that a user can log in from any machine without transferring any keys, and also that their keys are protected from a brute force attack (see slides mentioned above for a cost estimate).

5.0 Encryption
 - Private keys never leave the client node. Two random symmetric keys are generated for every file or directory (explicitly not convergent encryption, which leaks information)

5.1 Post-quantum cryptography
 - Files that haven't been shared with another user are already resistant to quantum computer based attacks. This is because the operations to decrypt them from logging in, to seeing plain-text, include only hashing and symmetric encryption, both of which are currently believed to not be significantly weakened with a quantum computer. 
 - Sharing files between users relies on asymmetric encryption for the initial follow requests. These use a hybrid of X25519 and ML-KEM-1024, so an attacker who logs them now can't decrypt them later with a quantum computer unless ML-KEM is broken too.
 - Writes are signed with a hybrid of Ed25519 and ML-DSA, so forging a change to a user's data requires breaking both.
 - A user's identity key uses SLH-DSA, which relies only on the security of a hash function.

6.0 Friend network
 - Anyone can send anyone else a "follow request". This amounts to "following" someone and is a one way protocol. This is stored in the target user's server, but the server cannot see who is sending the friend request (it is cryptographically blinded). 
 - The target user can respond to friend requests with their own friend request to make it bi-directional (the usual concept of a friend). 
 - Once onion routing is integrated, there will be no way for an attacker (or us) to deduce the friendship graph (who is friends with who). 
 
7.0 Sharing of a file (with another user, through a secret link, or publicly)
 - Once user A is being followed by user B, then A can share files with user B (B can revoke their following at any time)
 - File access control is based on the [cryptree](https://raw.githubusercontent.com/ianopolous/Peergos/master/papers/wuala-cryptree.pdf) system used by Wuala
 - A link can be generated to a file or a folder which can be shared with anyone through any medium. A link is of the form https://demo.peergos.net/#KEY_MATERIAL which has the property that even the link doesn't leak the file contents to the network, as the key material after the # is not sent to the server, but interpreted locally in the browser. We have extended cryptree to protect much more metadata, including file size, names, thumbnails, directory structure and more. 
 - A user can publish a capability to a file or folder they control which makes it publicly visible

Usage - running locally to log in to another instance
-----
Use this method to login to a Peergos account on another instance without any reliance on DNS or the TLS certificate authorities. 

1. Download a release from https://peergos.net/public/peergos/releases

2. If you download the jar, install Java - You will need Java >= 25 installed. 

3. Run Peergos with:

```
java -jar Peergos.jar daemon
```
or for the native packages:
```
peergos daemon
```
All the Peergos data will be stored in ~/.peergos by default, which can be overridden with the environment var or arg - PEERGOS_PATH. 

You can then access the web interface and login via http://localhost:8000.

In this mode of operation all your writes are proxied directly to your home server. The local instance caches any blocks you access for faster subsequent access. 

If you are using the packaged desktop app, or the default `peergos` launcher on macOS, you can point it at a self-hosted instance with:
```bash
peergos -server-url https://YOUR_PEERGOS_SERVER_DOMAIN
```
To make that persistent for the desktop app, add the following to `~/.peergos/config`:
```ini
server-url = https://YOUR_PEERGOS_SERVER_DOMAIN
```
For security, prefer `https` for remote servers. Plain `http` is only accepted for a server on the same machine, such as `http://localhost:8000`, or on your local network (see below).

Usage - logging in over your local network
-----
Use this method to run Peergos on one machine at home, like a NAS or an always-on desktop, and log in to it from the desktop app or the CLI on other machines on the same network, without a domain name or TLS certificate.

1. On the server machine, run Peergos listening on the network, and allow its port (8000 by default) through the firewall:
```
java -jar Peergos.jar daemon -generate-token true -listen-host 0.0.0.0
```
Sign up through the localhost link it prints, in a browser on that machine.

2. On each other machine, point the desktop app at the server's LAN address, either from the server settings on the login page, or with:
```bash
peergos -server-url http://192.168.1.10:8000
```
or persistently in `~/.peergos/config`:
```ini
server-url = http://192.168.1.10:8000
```

3. To use the CLI from another machine:
```
java -jar Peergos.jar shell -peergos-url http://192.168.1.10:8000
```

Plain `http` is accepted for private addresses (`10.x.x.x`, `172.16.x.x` - `172.31.x.x` and `192.168.x.x`) and for host names that resolve to one. Your password never leaves your machine, and everything you store is encrypted before it is sent, so others on the network can't read your files, but they can see and interfere with the traffic. If you don't trust everyone on your network, or want to log in from outside it, set up a domain name and TLS as described in self hosting below. Log in through the desktop app rather than a browser pointed at the LAN address: browsers only allow apps and large downloads on `https` or localhost pages.

Usage - self hosting
-----
Use this method to run a new home-server (which is best with a publicly routable IP, and always on machine) to create accounts on or migrate accounts to.

1. Download a release from https://peergos.net/public/peergos/releases

2. Install Java - You will need Java >= 25 installed. 

3. Run Peergos with:
```
java -jar Peergos.jar daemon -generate-token true
```

4. Ensure you can listen on a public IP address

   Some cloud hosts don't add your public ip to the network interfaces by default. For these cases you may need to run something like
```bash
   sudo ip address add MY.PUBLIC.IP dev eth0
```

All the Peergos data will be stored in ~/.peergos by default, which can be overridden with the environment var or arg - PEERGOS_PATH

You can then access the web interface and signup via the localhost address printed, which includes a single use signup token.

The config is stored in $PEERGOS_PATH/config, so for subsequent runs you can just use the following unless you want to override any config
```
java -jar Peergos.jar daemon
```

Note that whichever Peergos server you sign up through (your home server) will be storing your data, so if you don't intend on leaving your Peergos server running permanently, then we recommend signing up on https://peergos.net and then you can log in through a local Peergos instance and all your data will magically end up on the peergos.net server. Peergos can work behind NATs and firewalls, but we recommend using a server with a public IP. If you want to expose your web interface publicly you will need to arrange a domain name and TLS certificates (we recommend using nginx and letsencrypt). 

If you don't set up a domain name and TLS you can still log in to your account from another Peergos instance, e.g. one you run locally on your laptop - connections are routed securely over P2P TLS1.3 streams to your home server. In this case, any writes are proxied to your home server so your data is always persisted there. If you do expose your instance via a DNS name and TLS certificate, you will need to add this parameter:
> -public-server true

If you are also using a reverse proxy like nginx to terminate TLS you will need to tell Peergos which domain you are using with the following arg:
> -public-domain $YOUR_DOMAIN

And the TLS certificate will also need to cover the wildcard subdomain for the applications (like the PDF viewer, text editor, calendar, and custom 3rd party apps) to work. For example, it should have A records that cover $YOUR_DOMAIN and *.$YOUR_DOMAIN

If you are using a reverse proxy like nginx to terminate TLS here is a good example of the nginx config file (replace $YOUR_DOMAIN_NAME) (On SELinux enabled Linux distributions you need to make sure to allow nginx to access port 8000 tcp_socket.):
```
# Peergos server config

server {
    listen 80 default_server;
    listen [::]:80 default_server;

    location ^~ /.well-known {
         allow all;
         proxy_pass http://127.0.0.1:8888;
    }

    # redirect all HTTP requests to HTTPS with a 301 Moved Permanently response.
    return 301 https://$host$request_uri;
}

server {
        # SSL configuration
        listen 443 ssl http2;
        ssl_protocols TLSv1.2 TLSv1.3;
        ssl_prefer_server_ciphers on;
        ssl_session_cache shared:SSL:10m;
        ssl_session_timeout 10m;

        ssl_ciphers TLS_CHACHA20_POLY1305_SHA256:TLS_AES_256_GCM_SHA384:ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:!TLS_AES_128_GCM_SHA256;
        ssl_certificate /etc/letsencrypt/live/$YOUR_DOMAIN_NAME/fullchain.pem;
        ssl_certificate_key /etc/letsencrypt/live/$YOUR_DOMAIN_NAME/privkey.pem;

        add_header Strict-Transport-Security "max-age=31536000" always;
        server_name $YOUR_DOMAIN_NAME;

        client_max_body_size 2M;

        location / {
                proxy_pass http://127.0.0.1:8000;
                proxy_set_header X-Real-IP $remote_addr;
                proxy_set_header Host $http_host;
                allow all;
        }

	# pass through for letsencrypt
        location ^~ /.well-known {
                 allow all;
                 proxy_pass http://127.0.0.1:8888;
        }
}

```

Usage - self hosting (with docker)
-----
Get a docker image with:
```bash
docker pull ghcr.io/peergos/web-ui:master
```

Run the Peergos image with:
```bash
docker run --volume $(PEERGOS_PATH):/opt/peergos/data ghcr.io/peergos/web-ui:master daemon -listen-host 0.0.0.0 -public-domain $YOUR_DOMAIN_NAME -public-server true -ipfs-announce-addresses /ip4/$IP/tcp/4001,/ip4/$IP/udp/4001/quic-v1 -log-to-console true
```

### Creating a user

Any Peergos command can be run in the container the daemon is already running in. Note that `docker exec` doesn't use the image's entrypoint, so name it explicitly:
```bash
docker exec -it $CONTAINER /opt/peergos/docker-entrypoint.sh $COMMAND
```

Signing up needs a token, so first create one:
```bash
docker exec -it $CONTAINER /opt/peergos/docker-entrypoint.sh quota token create
```
This prints the token it created. Add `-count $N` to create several at once, and list the ones not yet used with `quota token list`.

Then sign up with that token, either in the web interface, at:
```
https://$YOUR_DOMAIN_NAME/?signup=true&token=$TOKEN
```
or in the shell:
```bash
docker exec -it $CONTAINER /opt/peergos/docker-entrypoint.sh shell -peergos-url http://localhost:8000
```
The shell asks for a username, and if that name isn't taken yet it generates a password for you and asks for the signup token.

Signing up consumes the token and gives the new user the default quota, which is 1 GiB unless you started the daemon with `-default-quota`.

### Setting a user's quota

```bash
docker exec -it $CONTAINER /opt/peergos/docker-entrypoint.sh quota set -username $USERNAME -quota 50g
```
The quota is in bytes, or with a k, m, g or t suffix. To check it:
```bash
docker exec -it $CONTAINER /opt/peergos/docker-entrypoint.sh quota show -username $USERNAME
```
Leave off `-username` to show every user on the server. These commands read and write the same quota database in your data volume that the daemon uses, so changes take effect immediately, without a restart.

Usage - self hosting (with S3 compatible blockstore)
-----
Follow the instructions for self hosting but add the following parameters (either on the command line, or in the .peergos/config file after first run):
```
-use-s3 true
-authed-s3-reads true
-direct-s3-writes true
-s3.accessKey $ACCESS_KEY
-s3.bucket $BUCKET
-s3.region $REGION
-s3.region.endpoint $ENDPOINT (e.g. us-east-1.linodeobjects.com)
-s3.secretKey #SECRET_KEY
```
N.B. Minio seems to have some issues, so with Minio use: -authed-s3-reads false -direct-s3-writes false

You will also need to set the cors.xml for the bucket to the following:
```
<CORSConfiguration>
  <CORSRule>
    <AllowedOrigin>https://$YOUR_DOMAIN</AllowedOrigin>
    <AllowedMethod>HEAD</AllowedMethod>
    <AllowedMethod>GET</AllowedMethod>
    <AllowedMethod>PUT</AllowedMethod>
    <AllowedHeader>*</AllowedHeader>
    <ExposeHeader>ETag</ExposeHeader>
    <ExposeHeader>Content-Length</ExposeHeader>
    <MaxAgeSeconds>3600</MaxAgeSeconds>
  </CORSRule>
</CORSConfiguration>
```
```
s3cmd setcors cors.xml s3://bucket
```

Usage - self hosting (with Postgres instead of sqlite)
-----
Follow the instructions for self hosting but add the following parameters (either on the command line, or in the .peergos/config file after first run):
```
-use-postgres true
-postgres.database $DATABASE
-postgres.host $HOST
-postgres.password $PASSWORD
-postgres.username $USERNAME
```

Usage - troubleshooting
-----
* You can run with "-log-to-console true" to also show any logging on the console. 
* The very first run will sync the pki and this takes several minutes. Subsequent runs should start within seconds. 


### CLI
There are a range of commands available from a command line. You can run -help to find the available commands or details on any command or sub-command. Most users should only need the *daemon* and *shell* commands, and maybe *identity* or *fuse*. You can use the *migrate* command to move all your data to a new server (where the command is run). 

```
>> java -Djava.library.path=native-lib -jar Peergos.jar -help
Main: Run a Peergos command
Sub commands:
	daemon: The user facing Peergos server
	shell: An interactive command-line-interface to a Peergos server
	fuse: Mount a Peergos user's filesystem natively
	quota: Manage quota of users on this server
	server-msg: Send and receive messages to/from users of this server
	gateway: Serve websites directly from Peergos
	migrate: Move a Peergos account to this server
	identity: Create or verify an identity proof
	ipfs: Install, configure and start IPFS daemon
	pki: Start the Peergos PKI Server that has already been bootstrapped
	pki-init: Bootstrap and start the Peergos PKI Server
```
or
```
>> java -Djava.library.path=native-lib -jar Peergos.jar identity -help
identity: Create or verify an identity proof

Sub commands:
	link: Link your Peergos identity to an account on another service.
	verify: Verify an identity link post from another service.
```

Mirror
--------
To mirror all of your data on another server first run the following command (on any instance):
> java -jar Peergos.jar mirror init -username $username -peergos-url https://YOUR_PEERGOS_SERVER_DOMAIN

It will ask for your password and then print three parameters you need to supply to the mirror daemon.

Then run daemon, on the instance you want to mirror your data, with the following additional args provided by the init command.
> java -jar Peergos.jar daemon -mirror.username $username -mirror.bat $mirrorBat -login-keypair $loginKeypair

This will then continuously mirror that user's data on this instance. 

Migrate
--------
To migrate to another server first ensure you have sufficient quota on it, then run the migrate command on it. 
> java -jar Peergos.jar migrate

It will ask for your username and password, mirror all your data locally, and then update the PKI to make this your home server. 

After migration, your identity is unchanged, all links to your data continue to work, and you keep your social graph without needing to tell anyone. 

Shell
--------
Various operation can be done using the shell.
```shell
java -jar Peergos.jar shell
```

To connect to a server you will need to provide the server address (including http/https), username and password.
```shell
Enter Server address
> https://peergos.net
Enter username
> demo
Enter password for 'demo'
> **************************************
Generating keys
Logging in
Retrieving Friends
demo@https://peergos.net >
```

To show all available commands
```shell
demo@https://peergos.net > help
```

Hint: The following command might be useful to do an initial upload for larger folders.
```shell
put local_path remote_path 
```

Sync
-----
There is a bi-directional sync client that will let you sync a native directory with a Peergos directory (or several pairs of directories). The recommended way to setup syncs is to use the desktop/mobile app. Run the app and login to the browser tab it opens to http://localhost:7777, and click on the sync icon in the left side bar. From there you can choose a host and Peergos folder to sync, and whether or not to sync deletes on either or both ends. 

If for some reason you must use the CLI then continue reading. 

To set this up first run:
```
>> java -jar Peergos.jar sync init -peergos-url https://peergos.net
```
And follow the prompts to enter your username, password and the Peergos dir you want to sync with. This will output something like:
```
>> Run the sync dir command with the following args: -links secret/z59vuwzfFDomTEuyeEw7rkofcd2vt5EnVffmAy5fnQe9V9MG36ZiBVY/3615659421#QUq6mf4gz8uk -local-dirs $LOCAL_DIR
```

Then run the sync client with:
```
>> java -jar Peergos.jar sync dir -peergos-url https://peergos.net -links secret/z59vuwzfFDomTEuyeEw7rkofcd2vt5EnVffmAy5fnQe9V9MG36ZiBVY/3615659421#QUq6mf4gz8uk -local-dirs /path/to/local/dir
```

FUSE (native folder mounting of Peergos)
--------
You can mount your Peergos space with the following command
```
>> java -Djava.library.path=native-lib -jar Peergos.jar fuse -peergos-url https://peergos.net -username $username -password $password
```

### MacOS FUSE prerequisites
Install osxfuse with
```
>> brew install --cask osxfuse
```

### Windows FUSE prerequisites
Install winfsp with
```
>> choco install winfsp
```

Webdav
------
You can run a local webdav bridge which allows you to access your Peergos files with any webdav compatible client. Run the following command (choose an arbitrary webdav username and password): 
```
>> peergos webdav -peergos-url https://peergos.net -username $username -PEERGOS_PASSWORD $password -webdav.username $webdav-username -PEERGOS_WEBDAV_PASSWORD $webdav-password
```
You can then browse to your home directory with http://localhost:8090/$YOUR-USERNAME

On Linux add `-webdav.authorization.scheme basic`, as GNOME's client (gvfs) can save files as empty with the default, digest.

Development
--------
### Dependencies
Requires jdk17 and ant to build. Use the following to install dependencies:
#### On debian
```shell
sudo apt-get install ant
sudo apt-get install openjdk-17-jdk
```
#### On macOS
```shell
brew install ant # installs openjdk as a dependency
ant -version
Apache Ant(TM) version 1.10.8 compiled on May 10 2020
```
### Build
Note that this doesn't include any web ui. For the full build including the web interface build https://github.com/peergos/web-ui
```shell
ant dist
```
### Cross compile to JS
```shell
ant gwtc
```
### Run tests
You need to have ant-optional installed:
#### On debian
```shell
sudo apt-get install ant-optional
```
#### On macOS
Nothing additional is needed for the ant package on macOS.

Running tests will install and configure the correct version of IPFS automatically, run the daemon, and terminate it afterwards. 
```shell
ant test
```

### Development Notes
The ``ant compile`` target will only compile sources in src/peergos/{client,server,shared} folders.
