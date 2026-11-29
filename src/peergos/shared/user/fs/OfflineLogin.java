package peergos.shared.user.fs;

import jsinterop.annotations.*;

/** What signing in read, for a local server to keep */
@JsType
public class OfflineLogin {
    public final String owner;
    public final OfflineCaps[] groups;
    /** Only these of the fragments the groups list were read */
    public final String[] fragments;

    public OfflineLogin(String owner, OfflineCaps[] groups, String[] fragments) {
        this.owner = owner;
        this.groups = groups;
        this.fragments = fragments;
    }
}
