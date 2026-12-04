package peergos.server;

import peergos.server.corenode.*;
import peergos.server.storage.*;

import java.util.*;

public class ServerProcesses {

    public final UserService localApi, p2pApi;
    public final IpfsWrapper ipfs;
    /** Present on the pki server */
    public final Optional<IpfsCoreNode> pki;

    public ServerProcesses(UserService localApi, UserService p2pApi, IpfsWrapper ipfs, Optional<IpfsCoreNode> pki) {
        this.localApi = localApi;
        this.p2pApi = p2pApi;
        this.ipfs = ipfs;
        this.pki = pki;
    }

    public ServerProcesses(UserService localApi, UserService p2pApi, IpfsWrapper ipfs) {
        this(localApi, p2pApi, ipfs, Optional.empty());
    }
}
