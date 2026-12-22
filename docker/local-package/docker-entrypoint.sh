#!/bin/bash -eu

# Adapted from docker-image-src/calver/coredb/docker-entrypoint.sh of Neo4j's Docker image, https://github.com/neo4j/docker-neo4j.
#
# Modifications Copyright (c) DozerDB
# https://dozerdb.org
#
# DozerDB removes the Enterprise licence-agreement check (DozerDB runs on Neo4j Community only) and prepares
# /metrics for every edition. It also keeps the product read-only for the server, gives the server a private copy of
# the configuration when it does not run as root, refuses directories the server's user cannot write instead of
# relying on world-writable ones and removes the secret inputs and the NEO4J_* setting variables that can hold a
# secret from the environment of the server. This script is the container's first process: it starts tini in its own
# place once the environment is clean, so that no process of the running container holds those variables. Started as
# root, it keeps the configuration root's, readable by the server's group and not writable by the server, and never
# writes or changes an owner through a link the server's user can make. It keeps Neo4j's umask; with the hardened
# profile (dbms.security.hardened) it starts the server with umask 0027, removes every setting variable from the
# server's environment, refuses a link or a multi-link file among the image's configuration files and reads a
# mounted /conf as strictly as a NEO4J_CONF folder. It passes the initial password to neo4j-admin in a private file
# instead of on its command line, and
# never prints a password or a value read from a secret file. A NEO4J_CONF folder given to the container is a
# read-only configuration source whose whole tree is read with the server user's rights and a clean environment and
# copied without the secret files, or the start is stopped; a neo4j.conf directory of one file per setting in it
# receives the settings this script adds as files of that form, and a NEO4J_* variable with no lower-case letter in
# its name (a Kubernetes service link) is not a setting. A /conf file that cannot be copied stops the start too, and
# the configuration the server reads admits no other user. The owner and mode of a file with more than one hard link
# are never changed, and the private files and directories of earlier starts of the same container are removed. The
# server's Bolt shutdown skips its quiet periods by default, so that docker stop ends with a complete shutdown.

cmd="$1"

# load useful utility functions
. /startup/utilities.sh

function is_readable
{
    # this code is fairly ugly but works no matter who this script is running as.
    # It would be nice if the writability tests could use this logic somehow.
    local _file=${1}
    perm=$(stat -c %a "${_file}")

    # everyone permission
    if [[ ${perm:2:1} -ge 4 ]]; then
        return 0
    fi
    # owner permissions
    if [[ ${perm:0:1} -ge 4 ]]; then
        if [[ "$(stat -c %U ${_file})" = "${userid}" ]] || [[ "$(stat -c %u ${_file})" = "${userid}" ]]; then
            return 0
        fi
    fi
    # group permissions
    if [[ ${perm:1:1} -ge 4 ]]; then
        if containsElement "$(stat -c %g ${_file})" "${groups[@]}" || containsElement "$(stat -c %G ${_file})" "${groups[@]}" ; then
            return 0
        fi
    fi
    return 1
}

function is_writable
{
    # It would be nice if this and the is_readable function could combine somehow
    local _file=${1}
    perm=$(stat -c %a "${_file}")

    # everyone permission
    if containsElement ${perm:2:1} 2 3 6 7; then
        return 0
    fi
    # owner permissions
    if containsElement ${perm:0:1} 2 3 6 7; then
        if [[ "$(stat -c %U ${_file})" = "${userid}" ]] || [[ "$(stat -c %u ${_file})" = "${userid}" ]]; then
            return 0
        fi
    fi
    # group permissions
    if containsElement ${perm:1:1} 2 3 6 7; then
        if containsElement "$(stat -c %g ${_file})" "${groups[@]}" || containsElement "$(stat -c %G ${_file})" "${groups[@]}" ; then
            return 0
        fi
    fi
    return 1
}

function set_owner
{
    # DozerDB: gives a directory and its contents to an owner ("<user>:<group>") and, with a mode, sets it, without
    # following symbolic links. A file with more than one hard link is left unchanged with a warning: it can be a
    # link, made by the server's user, to a file of the product, whose owner and mode must stay as they are.
    local _owner="${1}"
    local _directory="${2}"
    local _mode="${3:-}"
    local _linked
    while IFS= read -r -d '' _linked; do
        echo >&2 "Warning: ${_linked} has more than one hard link and is left unchanged;" \
            "remove it if it is not a file of yours."
    done < <(find "${_directory}" ! -type l ! -type d -links +1 -print0)
    # --no-dereference: an entry that became a link after find listed it is not followed either.
    find "${_directory}" ! -type l \( -type d -o -links 1 \) -exec chown --no-dereference "${_owner}" {} +
    if [ -n "${_mode}" ]; then
        find "${_directory}" ! -type l \( -type d -o -links 1 \) -exec chmod --no-dereference "${_mode}" {} +
    fi
}

function give_to_server_user
{
    # DozerDB: gives a directory and its contents to the server's user (see set_owner).
    set_owner "${userid}":"${groupid}" "$@"
}

function as_server_user
{
    # DozerDB: runs a command with the rights of the server's user and an environment holding only PATH, so that
    # what it reads is what the server could read, and a link to its own environment gives no secret input.
    if running_as_root; then
        su-exec "${userid}":"${groupid}" env -i PATH="${PATH}" "$@"
    else
        env -i PATH="${PATH}" "$@"
    fi
}

function hardened_in
{
    # DozerDB: whether the neo4j.conf of the folder ${1} (a file, or a directory of one file per setting) declares
    # dbms.security.hardened with a value other than "false" (an empty value is no declaration). It uses nothing of
    # this script, so that it can run in a shell of its own (see hardened_profile).
    local _conf="${1}/neo4j.conf"
    if [ -d "${_conf}" ]; then
        [ -f "${_conf}/dbms.security.hardened" ] || return 1
        awk '{ value = value $0 }
             END { gsub(/[ \t\r\n]/, "", value); exit value == "" || tolower(value) == "false" }' \
            "${_conf}/dbms.security.hardened" 2>/dev/null
    elif [ -f "${_conf}" ]; then
        awk '/^[ \t]*dbms\.security\.hardened[ \t]*([=: \t]|$)/ {
                 value = $0
                 sub(/^[ \t]*dbms\.security\.hardened[ \t]*[=:]?/, "", value)
                 gsub(/[ \t\r]/, "", value)
                 if (value != "" && tolower(value) != "false") { found = 1 }
             }
             END { exit !found }' "${_conf}" 2>/dev/null
    else
        return 1
    fi
}

function hardened_profile
{
    # DozerDB: whether the hardened profile is asked for: by the variable NEO4J_dbms_security_hardened, which
    # replaces the setting of the files when it is given, and otherwise by the neo4j.conf of the folder ${1}, read
    # with the rights of the server's user. Every value but "false" counts, and so does one declaration among
    # several: a value this script cannot evaluate (a command to expand, a repeated setting) gets the stricter
    # treatment, and the server itself decides whether it is valid.
    local _value
    _value="${NEO4J_dbms_security_hardened:-}"
    _value="${_value//[[:space:]]/}"
    if [ -n "${_value}" ]; then
        [ "${_value,,}" != "false" ]
        return
    fi
    if as_server_user bash -c "$(declare -f hardened_in); hardened_in \"\$@\"" hardened_in "${1}"; then
        return 0
    fi
    # Started as root, a file only root can read is read by root, as root copies it from a mounted /conf, but
    # never through a link.
    running_as_root && [ ! -L "${1}/neo4j.conf" ] && [ ! -L "${1}/neo4j.conf/dbms.security.hardened" ] &&
        hardened_in "${1}"
}

function is_secret_variable
{
    # DozerDB: whether a setting variable can hold a secret, by its name: a name with pass, secret, token, credential,
    # private key or API key in it (keystore and key passwords, an LDAP system password, API tokens and keys), every
    # dbms.security.oidc setting (their parameters can carry a client secret), and a jvm.additional setting
    # (server.jvm.additional, or dbms.jvm.additional, which Neo4j still migrates) when its value has such a word (a
    # -D system property with a password). Case is ignored. A secret under another name (pwd, a URL with
    # user:password@) is not recognised: it needs a _FILE variable or the hardened profile.
    local _name="${1,,}"
    local _pattern='pass|secret|token|credential|private_+key|api_*key'
    if [[ "${_name}" =~ ${_pattern} ]] || [[ "${_name}" == neo4j_dbms_security_oidc_* ]]; then
        return 0
    fi
    local _value="${!1:-}"
    [[ "${_name}" == *jvm_additional ]] && [[ "${_value,,}" =~ ${_pattern} ]]
}

function refuse_linked_configuration
{
    # DozerDB, hardened profile: a symbolic link, or a file with more than one hard link, among the configuration
    # files of the image stops the start before anything is written there. Started as root, this script writes the
    # settings into those files, and a link would take the write (or the server's read) to another file.
    local _entry
    _entry="$(find "${NEO4J_HOME}/conf" \( -type l -o ! -type d -links +1 \) -print -quit)"
    if [ -n "${_entry}" ]; then
        echo >&2 "${_entry} is a symbolic link or has more than one hard link. dbms.security.hardened refuses links" \
            "among the configuration files of ${NEO4J_HOME}/conf; the start is stopped." \
            "Mount the configuration at /conf or name its folder in NEO4J_CONF instead: links are followed there."
        exit 1
    fi
}

function remove_earlier_private_files
{
    # DozerDB: the private configuration, metrics directory and password file of an earlier start of this container
    # (its /tmp outlives a restart) are removed, so they do not pile up and no password is left behind by a start that
    # was killed. Their names carry the container's host name (its ID unless --hostname is given), and only names with
    # this container's mark are removed, so a /tmp shared with other containers keeps their files.
    # The names match mktemp's exact shape (ten random characters), so that a container whose host name extends
    # this one's (<host name>-conf.<x>) keeps its files.
    find "${TMPDIR:-/tmp}" -mindepth 1 -maxdepth 1 \( -user "$(id -u)" -o -user "${userid}" \) \
        \( -name "${private_prefix}-conf.??????????" -o -name "${private_prefix}-metrics.??????????" \
           -o -name "${private_prefix}-password.??????????" \) \
        -exec rm -rf -- {} +
}

function protect_configuration
{
    # DozerDB: the configuration the server reads, whatever was copied into it or written to it, admits no other
    # user. Started as root, it stays root's and the server's group reads it (files 640, directories 750), so that a
    # server that is taken over cannot change the configuration of its next start; Neo4j's image gives it to the
    # server's user. The private copy of a server that does not run as root is that user's (files 600, directories
    # 700).
    if running_as_root; then
        set_owner root:"${groupid}" "${NEO4J_CONF}" u=rwX,g=rX,o=
        find "${NEO4J_CONF}" -type f -links 1 -exec chmod 640 {} +
    else
        find "${NEO4J_CONF}" ! -type l -exec chmod u=rwX,go= {} +
        find "${NEO4J_CONF}" -type f -links 1 -exec chmod 600 {} +
    fi
}

function is_excluded
{
    # DozerDB: whether a configuration entry is one of the secret files given after it, as paths and as
    # "<device>:<inode>" identities that root recorded: the same path, the same file now (-ef), or the same identity,
    # so that a hard link, a bind mount or a path through another ConfigMap revision folder matches too, also when the
    # server's user cannot reach the secret's own path. A copy of a secret, or a second mount of the same Kubernetes
    # Secret, is a different file and does not match. Used by copy_configuration_tree in its own shell. A path begins
    # with "/" and an identity never does, so -ef is applied to paths only and never reads an identity as a path.
    local _entry="${1}"
    local _identity
    local _secret
    shift
    _identity="$(stat -L -c %d:%i -- "${_entry}" 2>/dev/null || true)"
    for _secret in "$@"; do
        if [[ "${_secret}" == /* ]]; then
            if [ "${_entry}" == "${_secret}" ] || [ "${_entry}" -ef "${_secret}" ]; then
                return 0
            fi
        elif [ "${_identity}" == "${_secret}" ]; then
            return 0
        fi
    done
    return 1
}

function copy_configuration_tree
{
    # DozerDB: the check and copy of copy_configuration_folder, run with the rights of the server's user. Arguments:
    # the source folder, the configuration folder to replace, the user named in the messages, then the paths and the
    # identities of the files to leave out. It uses nothing of this script but is_excluded, so that it can run in a
    # shell of its own. The files left out are not checked either: they are never read.
    local _source="${1}"
    local _destination="${2}"
    local _user="${3}"
    local _excluded=("${@:4}")
    local _entries=()
    local _left_out=()
    local _entry
    local _index
    local _status=0
    # One listing serves the check and the copy, so that no entry is copied unchecked and none is silently dropped;
    # cp resolves each path again, so a source that changes during the start is not checked again. The listing's exit
    # status is checked after the entries, so that an entry that cannot be read is named. Whether an entry is left out
    # is decided once, in the check pass, and the copy pass follows that decision.
    mapfile -d '' _entries < <(find -L "${_source}" -mindepth 1 -name '..*' -prune -o -print0)
    wait $! || _status=$?
    for _index in "${!_entries[@]}"; do
        _entry="${_entries[_index]}"
        _left_out[_index]=""
        if [ -f "${_entry}" ] && is_excluded "${_entry}" "${_excluded[@]}"; then
            _left_out[_index]=yes
            continue
        elif [ -L "${_entry}" ] && [ ! -e "${_entry}" ]; then
            echo >&2 "${_entry} is a broken symbolic link, or one whose target user ${_user} cannot reach;" \
                "the start is stopped."
            exit 1
        elif [ ! -f "${_entry}" ] && [ ! -d "${_entry}" ]; then
            echo >&2 "${_entry} is not a regular file or a folder (a special file); the start is stopped."
            exit 1
        elif [ ! -r "${_entry}" ] || { [ -d "${_entry}" ] && [ ! -x "${_entry}" ]; }; then
            echo >&2 "The configuration entry ${_entry} is not readable for user ${_user}; the start is stopped."
            exit 1
        fi
    done
    if [ "${_status}" -ne 0 ]; then
        echo >&2 "The configuration folder ${_source} could not be read completely (see above); the start is stopped."
        exit 1
    fi
    if ! find "${_destination}" -mindepth 1 -maxdepth 1 -exec rm -rf -- {} +; then
        echo >&2 "The configuration in ${_destination} could not be replaced; the start is stopped."
        exit 1
    fi
    for _index in "${!_entries[@]}"; do
        _entry="${_entries[_index]}"
        local _target="${_destination}/${_entry#"${_source}"/}"
        if [ -n "${_left_out[_index]}" ]; then
            echo "The secret file ${_entry} is left out of the configuration."
        elif [ -d "${_entry}" ]; then
            if ! mkdir "${_target}"; then
                echo >&2 "The configuration folder ${_entry} could not be copied; the start is stopped."
                exit 1
            fi
        elif ! cp --dereference "${_entry}" "${_target}"; then
            echo >&2 "The configuration file ${_entry} could not be copied; the start is stopped."
            exit 1
        fi
    done
}

function copy_configuration_folder
{
    # DozerDB: copies the folder that NEO4J_CONF names (or, with the hardened profile, a mounted /conf) into the
    # configuration the server reads, or stops the start,
    # so that the server reads what Neo4j's server would read from that folder, plus the settings this script adds.
    # The whole tree is copied with its structure and with symbolic links followed (a Kubernetes ConfigMap or secret
    # links each file into a hidden folder), so a neo4j.conf directory of one file per setting stays one. Entries
    # whose names begin with "..", the internals of such a mount, are skipped; other hidden entries are copied, and
    # the server ignores them as Neo4j's does. A broken link, a special file, an entry that cannot be read and a
    # failed copy stop the start, and the tree is checked before anything is removed. The file that NEO4J_AUTH_PATH
    # names and the files that the NEO4J_*_FILE variables name (secret_files) are left out, as Neo4j's image never
    # copies them: a secret does not belong in the configuration, its backups or dump-config. Root records each one's
    # device and inode before the copy, which runs as the server's user and may not reach the secret's path.
    # The tree is read with the rights of the server's user, as Neo4j's server, which runs as that user, reads it:
    # started as root, the check and copy run through su-exec, so a link reaches only what that user can read, and a
    # file only root can read stops the start instead of being copied. They run with an environment holding only
    # PATH, so a link to /proc/self/environ copies no secret input.
    local _source="${1}"
    local _excluded=()
    local _destination
    _destination="$(realpath -m -- "${NEO4J_CONF}")"
    # A source that contains the configuration folder would be copied into itself, and one inside it would be
    # emptied before it is copied.
    if [[ "${_destination}/" == "${_source%/}/"* ]] || [[ "${_source}/" == "${_destination}/"* ]]; then
        echo >&2 "${config_from_variable:+NEO4J_CONF names }${_source}, which contains or lies inside" \
            "${_destination}, the configuration the server reads; the start is stopped."
        exit 1
    fi
    local _secrets=("${secret_files[@]}")
    if [ -n "${NEO4J_AUTH_PATH:-}" ]; then
        _secrets+=("${NEO4J_AUTH_PATH}")
    fi
    local _secret
    local _identity
    for _secret in "${_secrets[@]}"; do
        _excluded+=("$(realpath -s -m -- "${_secret}")")
        # One stat, so that a secret that disappears in between cannot add an empty identity.
        if _identity="$(stat -L -c %d:%i -- "${_secret}" 2>/dev/null)"; then
            _excluded+=("${_identity}")
        fi
    done
    debug_msg "Copying the tree of ${_source} to ${NEO4J_CONF} as ${userid}"
    local _target="${NEO4J_CONF}"
    if running_as_root; then
        # The configuration folder stays root's, so the server's user copies the tree into a private folder of its
        # own (removed below, or by the next start), and root moves the copy in.
        _target="$(mktemp -d -t "${private_prefix}-conf.XXXXXXXXXX")"
        chown "${userid}":"${groupid}" "${_target}"
    fi
    as_server_user bash -eu -c \
        "$(declare -f is_excluded copy_configuration_tree); copy_configuration_tree \"\$@\"" \
        copy_configuration_tree "${_source}" "${_target}" "${userid}" "${_excluded[@]}"
    if running_as_root; then
        # The copy holds folders and regular files only (links were followed); anything else is not moved in.
        local _unexpected
        _unexpected="$(find "${_target}" -mindepth 1 ! -type f ! -type d -print -quit)"
        if [ -n "${_unexpected}" ] ||
            ! find "${NEO4J_CONF}" -mindepth 1 -maxdepth 1 -exec rm -rf -- {} + ||
            ! cp --recursive --no-dereference --no-preserve=all "${_target}"/. "${NEO4J_CONF}"; then
            echo >&2 "The configuration in ${NEO4J_CONF} could not be replaced${_unexpected:+ (${_unexpected})};" \
                "the start is stopped."
            exit 1
        fi
        rm -rf -- "${_target}"
    fi
}

function setting_value
{
    # DozerDB: the value of setting ${2} in the configuration folder ${1}. In a neo4j.conf directory of one file per
    # setting the setting's file holds the value (empty when there is none); otherwise upstream's lookup in neo4j.conf.
    if [ -d "${1}"/neo4j.conf ]; then
        cat "${1}/neo4j.conf/${2}" 2>/dev/null || true
    else
        cat "${1}"/neo4j.conf | grep "${2}" | sed -E 's/.*=(.*)/\1/'
    fi
}

function check_setting_file
{
    # DozerDB: in a configuration directory of one file per setting (a neo4j.conf directory), Neo4j's server reads
    # each top-level regular file whose name does not begin with "." as one setting: the file name is the setting and
    # the whole content is its value. A setting whose name the server would skip, or whose entry is not a regular
    # file, would be dropped, so the start is stopped instead.
    local _file="${1}/${2}"
    if [[ "${2}" == .* ]] || [ -L "${_file}" ] || { [ -e "${_file}" ] && [ ! -f "${_file}" ]; }; then
        echo >&2 "The setting ${2} cannot be written as ${_file}, which the server would not read;" \
            "the start is stopped."
        exit 1
    fi
}

function write_setting_file
{
    # DozerDB: writes a setting into a configuration directory of one file per setting (see check_setting_file), with
    # no line break after the value, as a ConfigMap holds it. With "append", the value is added on a line of its own,
    # as the server joins repeated server.jvm.additional declarations.
    local _directory="${1}"
    local _setting="${2}"
    local _value="${3}"
    local _mode="${4:-}"
    check_setting_file "${_directory}" "${_setting}"
    if [ "${_mode}" == "append" ] && [ -s "${_directory}/${_setting}" ]; then
        printf '\n%s' "${_value}" >> "${_directory}/${_setting}"
    else
        printf '%s' "${_value}" > "${_directory}/${_setting}"
    fi
}

function check_mounted_folder_readable
{
    local _directory=${1}
    debug_msg "checking ${_directory} is readable"
    if ! is_readable "${_directory}"; then
        print_permissions_advice_and_fail "${_directory}" "${userid}" "${groupid}"
    fi
}

function check_mounted_folder_writable_with_chown
{
# The /data and /log directory are a bit different because they are very likely to be mounted by the user but not
# necessarily writable.
# This depends on whether a user ID is passed to the container and which folders are mounted.
#
#   No user ID passed to container:
#   1) No folders are mounted.
#      The /data and /log folder are owned by neo4j by default, so should be writable already.
#   2) Both /log and /data are mounted.
#      This means on start up, /data and /logs are owned by an unknown user and we should chown them to neo4j for
#      backwards compatibility.
#
#   User ID passed to container:
#   1) Both /data and /logs are mounted
#      The /data and /logs folders are owned by an unknown user but we *should* have rw permission to them.
#      That should be verified and error (helpfully) if not.
#   2) User mounts /data or /logs *but not both*
#      The  unmounted folder is still owned by neo4j, which should already be writable. The mounted folder should
#      have rw permissions through user id. This should be verified.
#   3) No folders are mounted.
#      The /data and /log folder are owned by neo4j by default, and these are already writable by the user.
#      (This is a very unlikely use case).

    local mountFolder=${1}
    debug_msg "checking ${mountFolder} is writable"
    if running_as_root && ! secure_mode_enabled; then
        # check folder permissions
        if ! is_writable "${mountFolder}" ;  then
            # warn that we're about to chown the folder and then chown it
            echo "Warning: Folder mounted to \"${mountFolder}\" is not writable from inside container. Changing folder owner to ${userid}."
            give_to_server_user "${mountFolder}"
        # check permissions on files in the folder
        elif [ $(su-exec "${userid}":"${groupid}" find "${mountFolder}" -not -writable | wc -l) -gt 0 ]; then
            echo "Warning: Some files inside \"${mountFolder}\" are not writable from inside container. Changing folder owner to ${userid}."
            give_to_server_user "${mountFolder}"
        fi
    else
        # DozerDB: the image's own directories are not world-writable, so ownership by neo4j does not make a folder
        # writable for another user ID; every folder the server writes must be writable by the user it runs as.
        if [[ ! -w "${mountFolder}" ]]; then
            print_permissions_advice_and_fail "${mountFolder}" "${userid}" "${groupid}"
        fi
    fi
}

function load_plugin_from_location
{
  # Install a plugin from location at runtime.
  local _plugin_name="${1}"
  local _location="${2}"

  local _plugins_dir="${NEO4J_HOME}/plugins"
  if [ -d /plugins ]; then
    local _plugins_dir="/plugins"
  fi

  local _destination="${_plugins_dir}/${_plugin_name}.jar"

  # Now we install the plugin that is shipped with Neo4j
  for filename in ${_location}; do
    echo "Installing Plugin '${_plugin_name}' from ${_location} to ${_destination}"
    # DozerDB: the plugin is written to a new file of this script's own (mktemp refuses an existing name) and moved
    # into place, so that a link the server's user left under the plugin's name in a /plugins folder it can write
    # is replaced, and root writes nothing through it.
    local _new
    _new="$(mktemp "${_plugins_dir}/.${_plugin_name}.XXXXXXXXXX")"
    cp --preserve "${filename}" "${_new}"
    chmod +rw "${_new}"
    mv --no-target-directory --force "${_new}" "${_destination}"
  done

  if ! is_readable "${_destination}"; then
    echo >&2 "Plugin at '${_destination}' is not readable"
    exit 1
  fi
}

function load_plugin_from_url
{
    # Load a plugin at runtime. The provided github repository must have a versions.json on the master branch with the
    # correct format.
    local _plugin_name="${1}" #e.g. apoc, graph-algorithms, graph-ql

    local _plugins_dir="${NEO4J_HOME}/plugins"
    if [ -d /plugins ]; then
        local _plugins_dir="/plugins"
    fi
    local _versions_json_url="$(jq --raw-output "with_entries( select(.key==\"${_plugin_name}\") ) | to_entries[] | .value.versions" /startup/neo4j-plugins.json )"
    debug_msg "Will read ${_plugin_name} versions.json from ${_versions_json_url}"
    # Using the same name for the plugin irrespective of version ensures we don't end up with different versions of the same plugin
    local _destination="${_plugins_dir}/${_plugin_name}.jar"
    local _neo4j_version="$(neo4j --version | cut -d' ' -f2)"

    # Now we call out to github to get the versions.json for this plugin and we parse that to find the url for the correct plugin jar for our neo4j version
    echo "Fetching versions.json for Plugin '${_plugin_name}' from ${_versions_json_url}"
    local _versions_json
    if ! _versions_json="$(wget -q --timeout 300 --tries 30 -O - "${_versions_json_url}")"; then
        debug_msg "ERROR: could not fetch '${_versions_json}'"
        echo >&2 "ERROR: could not query ${_versions_json_url} for plugin compatibility information.
    This could indicate a problem with your network or this container's network settings.
    Neo4j will continue to start, but \"${_plugin_name}\" will not be loaded."
        return 1
    fi
    local _plugin_jar_url="$(echo "${_versions_json}" | jq -L/startup --raw-output "import \"semver\" as lib; [ .[] | select(.neo4j|lib::semver(\"${_neo4j_version}\")) ] | min_by(.neo4j) | .jar")"
    if [[ -z "${_plugin_jar_url}" ]] || [[ "${_plugin_jar_url}" == "null" ]]; then
        debug_msg "ERROR: '${_versions_json_url}' does not contain an entry for ${_neo4j_version}"
        echo >&2 "ERROR: No compatible \"${_plugin_name}\" plugin found for Neo4j ${_neo4j_version} ${NEO4J_EDITION}.
    This can happen with the newest Neo4j versions when a compatible plugin has not yet been released.
    You can either use an older version of Neo4j, or continue without ${_plugin_name}.
    Neo4j will continue to start, but \"${_plugin_name}\" will not be loaded."
    else
        echo "Installing Plugin '${_plugin_name}' from ${_plugin_jar_url} to ${_destination} "
        # DozerDB: as in load_plugin_from_location, the download goes to a new file of this script's own, which
        # gets the mode a download would have (644) and is moved into place: a link under the plugin's name is
        # replaced, never written through.
        local _new
        _new="$(mktemp "${_plugins_dir}/.${_plugin_name}.XXXXXXXXXX")"
        if ! wget -q --timeout 300 --tries 30 --output-document="${_new}" "${_plugin_jar_url}"; then
            rm -f -- "${_new}"
            echo >&2 "ERROR: could not download ${_plugin_jar_url}"
            exit 1
        fi
        chmod 644 "${_new}"
        mv --no-target-directory --force "${_new}" "${_destination}"

        if ! is_readable "${_destination}"; then
            echo >&2 "Plugin at '${_destination}' is not readable"
        exit 1
        fi
    fi
}

function apply_plugin_default_configuration
{
    # Set the correct Load a plugin at runtime. The provided github repository must have a versions.json on the master branch with the
    # correct format.
    local _plugin_name="${1}" #e.g. apoc, graph-algorithms, graphql
    local _reference_conf="${2}" # used to determine if we can override properties
    local _neo4j_conf="${NEO4J_CONF}/neo4j.conf"

    local _property _value
    echo "Applying default values for plugin ${_plugin_name} to neo4j.conf"
    for _entry in $(jq  --compact-output --raw-output "with_entries( select(.key==\"${_plugin_name}\") ) | to_entries[] | .value.properties | to_entries[]" /startup/neo4j-plugins.json); do
        _property="$(jq --raw-output '.key' <<< "${_entry}")"
        _value="$(jq --raw-output '.value' <<< "${_entry}")"
        debug_msg "${_plugin_name} requires setting ${_property}=${_value}"

        # DozerDB: a neo4j.conf directory holds one file per setting (see check_setting_file).
        if [ -d "${_neo4j_conf}" ]; then
            if [ -e "${_reference_conf}/${_property}" ]; then
                echo "Skipping ${_property} for plugin ${_plugin_name} because it is already set."
                echo "You may need to add ${_value} to the ${_property} setting in your configuration file."
            elif [ -e "${_neo4j_conf}/${_property}" ]; then
                # Checked here as well as in write_setting_file, so that the cat below never reads a folder or a link.
                check_setting_file "${_neo4j_conf}" "${_property}"
                write_setting_file "${_neo4j_conf}" "${_property}" "${_value},$(cat "${_neo4j_conf}/${_property}")"
                debug_msg "${_property} was already in the configuration directory, so ${_value} was added to it."
            else
                write_setting_file "${_neo4j_conf}" "${_property}" "${_value}"
                debug_msg "${_property}=${_value} has been added to the configuration directory."
            fi
            continue
        fi
        # the first grep strips out comments
        if grep -o "^[^#]*" "${_reference_conf}" | grep -q --fixed-strings "${_property}=" ; then
            # property is already set in the user provided config. In this case we don't override what has been set explicitly by the user.
            echo "Skipping ${_property} for plugin ${_plugin_name} because it is already set."
            echo "You may need to add ${_value} to the ${_property} setting in your configuration file."
        else
            if grep -o "^[^#]*" "${_neo4j_conf}" | grep -q --fixed-strings "${_property}=" ; then
                sed --in-place "s/${_property}=/&${_value},/" "${_neo4j_conf}"
                debug_msg "${_property} was already in the configuration file, so ${_value} was added to it."
            else
                echo -e "\n${_property}=${_value}" >> "${_neo4j_conf}"
                debug_msg "${_property}=${_value} has been added to the configuration file."
            fi
        fi
    done
}

function install_neo4j_plugins
{
    # first verify that the requested plugins are valid.
    debug_msg "One or more NEO4J_PLUGINS have been requested."
    local _known_plugins=($(jq --raw-output "keys[]" /startup/neo4j-plugins.json))
    debug_msg "Checking requested plugins are known and can be installed."
    for plugin_name in $(echo "${NEO4J_PLUGINS}" | jq --raw-output '.[]'); do
        if ! containsElement "${plugin_name}" "${_known_plugins[@]}"; then
            printf >&2 "\"%s\" is not a known Neo4j plugin. Options are:\n%s" "${plugin_name}" "$(jq --raw-output "keys[1:][]" /startup/neo4j-plugins.json)"
            exit 1
        fi
    done

    # DozerDB: the image's plugins directory is read-only for every user but root, so a server that does not run as
    # root installs plugins only into a mounted /plugins folder it can write.
    local _plugins_dir="${NEO4J_HOME}/plugins"
    if [ -d /plugins ]; then
        _plugins_dir="/plugins"
    fi
    if [ ! -w "${_plugins_dir}" ]; then
        echo >&2 "NEO4J_PLUGINS needs a plugins folder that user ${userid} can write, and ${_plugins_dir} is read-only for it.
Mount a /plugins folder that this user can write, or start the container as root."
        exit 1
    fi

    # We store a copy of the config before we modify it for the plugins to allow us to see if there are user-set values in the input config that we shouldn't override
    local _old_config
    if [ -d "${NEO4J_CONF}"/neo4j.conf ]; then
        # DozerDB: a neo4j.conf directory of one file per setting is kept as a copy of that directory, made in a
        # directory that mktemp creates.
        _old_config="$(mktemp -d)"
        cp -R "${NEO4J_CONF}"/neo4j.conf/. "${_old_config}"
    else
        _old_config="$(mktemp)"
        if [ -e "${NEO4J_CONF}"/neo4j.conf ]; then
            cp "${NEO4J_CONF}"/neo4j.conf "${_old_config}"
        else
            touch "${NEO4J_CONF}"/neo4j.conf
            touch "${_old_config}"
        fi
    fi
    for plugin_name in $(echo "${NEO4J_PLUGINS}" | jq --raw-output '.[]'); do
        debug_msg "Plugin ${plugin_name} has been requested"
        local _location="$(jq --raw-output "with_entries( select(.key==\"${plugin_name}\") ) | to_entries[] | .value.location" /startup/neo4j-plugins.json )"
        if [ "${_location}" != "null" -a -n "$(shopt -s nullglob; echo ${_location})" ]; then
            debug_msg "$plugin_name is already in the container at ${_location}"
            load_plugin_from_location "${plugin_name}" "${_location}"
            debug_msg "Applying plugin specific configurations."
            apply_plugin_default_configuration "${plugin_name}" "${_old_config}"
        else
            debug_msg "$plugin_name must be downloaded."
            if load_plugin_from_url "${plugin_name}"; then
                debug_msg "Applying plugin specific configurations."
                apply_plugin_default_configuration "${plugin_name}" "${_old_config}"
            fi
        fi
    done
    # DozerDB: the copy may be a directory.
    rm -rf "${_old_config}"
}

function add_docker_default_to_conf
{
    # docker defaults should NOT overwrite values already in the conf file
    local _setting="${1}"
    local _value="${2}"

    # DozerDB: a neo4j.conf directory holds one file per setting (see check_setting_file).
    if [ -d "${NEO4J_CONF}"/neo4j.conf ]; then
        if [ ! -e "${NEO4J_CONF}/neo4j.conf/${_setting}" ]; then
            debug_msg "Wrote ${_setting}=${_value} to ${NEO4J_CONF}/neo4j.conf/${_setting}"
            write_setting_file "${NEO4J_CONF}"/neo4j.conf "${_setting}" "${_value}"
        fi
    elif [ ! -e "${NEO4J_CONF}"/neo4j.conf ] || ! grep -q "^${_setting}=" "${NEO4J_CONF}"/neo4j.conf
    then
        debug_msg "Appended ${_setting}=${_value} to ${NEO4J_CONF}/neo4j.conf"
        echo -e "\n"${_setting}=${_value} >> "${NEO4J_CONF}"/neo4j.conf
    fi
}

function setting_given
{
    # DozerDB: whether the operator gives setting ${1}: as a NEO4J_* variable with a value (written to the
    # configuration after the Docker defaults), as the setting's file in a neo4j.conf directory, or as a line of
    # neo4j.conf in any form the server reads it. The server reads neo4j.conf as Java properties: white space may lead
    # the line and surround the "=" or ":" after the name, white space alone may separate the name from its value, or
    # the name may stand alone (an empty value). A line that continues the value of the line before (one ending in an
    # odd number of backslashes) still counts as given: the default is then left out, as upstream's own check does.
    local _setting="${1}"
    local _variable
    _variable="NEO4J_$(echo "${_setting}" | sed 's|_|__|g' | sed 's|\.|_|g')"
    if [ -n "${!_variable:-}" ]; then
        return 0
    fi
    if [ -d "${NEO4J_CONF}"/neo4j.conf ]; then
        [ -e "${NEO4J_CONF}/neo4j.conf/${_setting}" ]
        return
    fi
    [ -e "${NEO4J_CONF}"/neo4j.conf ] &&
        grep -q -E "^[[:space:]]*${_setting//./\\.}([[:space:]]*[=:]|[[:space:]]|$)" "${NEO4J_CONF}"/neo4j.conf
}

function add_bolt_quiet_period_default
{
    # DozerDB: the server finishes its shutdown within the grace of docker stop (10 s by default). After the databases
    # have stopped, Neo4j's Bolt server waits a quiet period of 5 s for its accepting threads and then another for its
    # connection threads (internal.dbms.bolt.netty_server_shutdown_quiet_period_duration), so docker stop kills the
    # server (exit 137) before it logs Stopped. and closes its logs. With a quiet period of 0 s, the value Neo4j's own
    # test servers use, each thread group ends once its queued work is done, and the container exits with the
    # server's 0. A quiet period the operator gives wins, also under the older whole-seconds names the server migrates
    # to the new one only when that is not set (a default written beside them would silently replace their value).
    local _name
    for _name in "internal.dbms.bolt.netty_server_shutdown_quiet_period_duration" \
        "internal.dbms.bolt.netty_server_shutdown_quiet_period" \
        "unsupported.dbms.bolt.netty_server_shutdown_quiet_period"; do
        if setting_given "${_name}"; then
            debug_msg "${_name} is set; the Bolt shutdown quiet period keeps its value"
            return
        fi
    done
    add_docker_default_to_conf "internal.dbms.bolt.netty_server_shutdown_quiet_period_duration" "0s"
}

function add_env_setting_to_conf
{
    # settings from environment variables should overwrite values already in the conf
    local _setting=${1}
    local _value=${2}
    # DozerDB: a value read from a secret file is never printed.
    local _shown_value=${_value}
    if [ "${3:-}" == "secret" ]; then
        _shown_value="<value from a secret file>"
    fi
    local _conf_file
    local _append_not_replace_configs=("server.jvm.additional")

    # different settings need to go in different files now.
    case "$(echo ${_setting} | cut -d . -f 1)" in
        apoc)
            _conf_file="${NEO4J_CONF}"/apoc.conf
        ;;
        *)
            _conf_file="${NEO4J_CONF}"/neo4j.conf
        ;;
    esac

    # DozerDB: a configuration directory of one file per setting gets the setting as a file of that form.
    if [ -d "${_conf_file}" ]; then
        debug_msg "Wrote ${_setting}=${_shown_value} to ${_conf_file}/${_setting}"
        if containsElement "${_setting}" "${_append_not_replace_configs[@]}"; then
            write_setting_file "${_conf_file}" "${_setting}" "${_value}" append
        else
            write_setting_file "${_conf_file}" "${_setting}" "${_value}"
        fi
        return
    fi
    if [ -e "${_conf_file}" ] && grep -q -F "${_setting}=" "${_conf_file}"; then
        if containsElement "${_setting}" "${_append_not_replace_configs[@]}"; then
            debug_msg "${_setting} will be appended to ${_conf_file} without replacing existing settings."
        else
            # Remove any lines containing the setting already
            debug_msg "Removing existing setting for ${_setting} in ${_conf_file}"
            sed --in-place "/^${_setting}=.*/d" "${_conf_file}"
        fi
    fi
    # Then always append setting to file
    debug_msg "Appended ${_setting}=${_shown_value} to ${_conf_file}"
    echo "${_setting}=${_value}" >> "${_conf_file}"
}

function set_initial_password
{
    local _neo4j_auth="${1}"

    # set the neo4j initial password only if you run the database server
    if [ "${cmd}" == "neo4j" ]; then
        if [ "${_neo4j_auth:-}" == "none" ]; then
            debug_msg "Authentication is requested to be unset"
            add_env_setting_to_conf "dbms.security.auth_enabled" "false"
            # DozerDB: this is the last write to the configuration; in a neo4j.conf directory of one file per setting
            # it creates a file, which is made private to the server's user like the rest.
            protect_configuration
        elif [[ "${_neo4j_auth:-}" =~ ^([^/]+)\/([^/]+)/?([tT][rR][uU][eE])?$ ]]; then
            admin_user="${BASH_REMATCH[1]}"
            password="${BASH_REMATCH[2]}"
            do_reset="${BASH_REMATCH[3]}"

            if [ "${password}" == "neo4j" ]; then
                echo >&2 "Invalid value for password. It cannot be 'neo4j', which is the default."
                exit 1
            fi
            if [ "${admin_user}" != "neo4j" ]; then
                echo >&2 "Invalid admin username, it must be neo4j."
                exit 1
            fi

            # this line has an inbuilt assumption that any configuration settings from the environment have already been applied to neo4j.conf
            local _min_password_length=""
            # DozerDB: setting_value also reads a neo4j.conf directory of one file per setting.
            _min_password_length=$(setting_value "${NEO4J_CONF}" dbms.security.auth_minimum_password_length)
            if [ "${#password}" -lt "${_min_password_length:-"8"}" ]; then
                echo >&2 "Invalid value for password. The minimum password length is 8 characters.
If Neo4j fails to start, you can:
  1) Use a stronger password.
  2) Set configuration dbms.security.auth_minimum_password_length to override the minimum password length requirement.
  3) Set environment variable NEO4J_dbms_security_auth__minimum__password__length to override the minimum password length requirement."
            fi

            if running_as_root; then
                # running set-initial-password as root will create subfolders to /data as root, causing startup fail when neo4j can't read or write the /data/dbms folder
                # creating the folder first will avoid that
                # DozerDB: /data belongs to the server's user, which can put a link in the place of /data/dbms. Root
                # creates nothing behind such a link and never changes the owner of what it names (the
                # configuration, for example): the link is left alone, and neo4j-admin, which runs as the server's
                # user, reaches only what that user can write.
                if [ -L /data/dbms ]; then
                    echo >&2 "Warning: /data/dbms is a symbolic link and is left unchanged;" \
                        "its owner is not changed and nothing is created behind it."
                else
                    mkdir -p /data/dbms
                    debug_msg "Making sure /data/dbms is owned by ${userid}:${groupid}"
                    chown --no-dereference "${userid}":"${groupid}" /data/dbms
                fi
            fi

            local extra_args=()
            if [ "${do_reset}" == "true" ]; then
                extra_args+=("--require-password-change")
            fi
            if [ "${EXTENDED_CONF+"yes"}" == "yes" ]; then
                extra_args+=("--expand-commands")
            fi
            if debugging_enabled; then
                extra_args+=("--verbose")
            fi
            # DozerDB: the password reaches neo4j-admin in a private argument file (its command-line parser reads
            # @<file> arguments), not on a command line that every process in the container can read. The file holds
            # one double-quoted argument: backslash, double quote and line breaks are escaped, and a leading @ is
            # doubled so that it is not read as another argument file.
            local _quoted="${password//\\/\\\\}"
            _quoted="${_quoted//\"/\\\"}"
            _quoted="${_quoted//$'\n'/\\n}"
            _quoted="${_quoted//$'\r'/\\r}"
            if [[ "${_quoted}" == @* ]]; then
                _quoted="@${_quoted}"
            fi
            # A global, so that the EXIT trap removes the file whenever the script ends before it is removed below.
            _password_file=""
            trap 'rm -f -- "${_password_file:-}"' EXIT
            _password_file="$(mktemp -t "${private_prefix}-password.XXXXXXXXXX")"
            printf '"%s"\n' "${_quoted}" > "${_password_file}"
            unset _quoted
            if running_as_root; then
                chown "${userid}":"${groupid}" "${_password_file}"
            fi
            debug_msg "Setting initial password"
            debug_msg "${neo4j_admin_cmd} dbms set-initial-password @<private file> ${extra_args[*]}"
            local _status=0
            ${neo4j_admin_cmd} dbms set-initial-password "@${_password_file}" "${extra_args[@]}" || _status=$?
            rm -f -- "${_password_file}"
            trap - EXIT
            if [ "${_status}" -ne 0 ]; then
                exit "${_status}"
            fi

        elif [ -n "${_neo4j_auth:-}" ]; then
            # DozerDB: the value is not printed, since it is meant to hold a password.
            echo >&2 "Invalid value for NEO4J_AUTH (the value is not shown):" \
                "use neo4j/<password>, neo4j/<password>/true or none."
            exit 1
        fi
    fi
}

# ==== CODE STARTS ====
debug_msg "DEBUGGING ENABLED"

# If we're running as root, then run as the neo4j user. Otherwise
# docker is running with --user and we simply use that user.  Note
# that su-exec, despite its name, does not replicate the functionality
# of exec, so we need to use both
# DozerDB: tini, which forwards signals and reaps processes, is started by this script in its own place (below) and
# not by the image's ENTRYPOINT, because a process keeps the environment it was started with: started first, tini
# would hold every variable of the container, the plain secret ones among them, for as long as the container runs,
# readable through /proc/1/environ by the server's user under --user. While this script is the first process it
# handles the signals of "docker stop" itself (a first process ignores a signal it does not handle); bash acts on
# them when the command it is waiting for ends. Under another init (docker run --init) nothing changes here.
init_cmd=""
if [ "$$" == "1" ]; then
  init_cmd="tini -g --"
  trap 'exit 143' TERM
  trap 'exit 130' INT
fi
readonly init_cmd
if running_as_root; then
  userid="neo4j"
  groupid="neo4j"
  groups=($(id -G neo4j))
  exec_cmd="exec ${init_cmd} su-exec neo4j:neo4j"
  neo4j_admin_cmd="su-exec neo4j:neo4j neo4j-admin"
  debug_msg "Running as root user inside neo4j image"
else
  userid="$(id -u)"
  groupid="$(id -g)"
  groups=($(id -G))
  exec_cmd="exec ${init_cmd}"
  neo4j_admin_cmd="neo4j-admin"
  debug_msg "Running as user ${userid}:${groupid} inside neo4j image"
fi
readonly userid
readonly groupid
readonly groups
readonly exec_cmd
readonly neo4j_admin_cmd

# DozerDB: the product (bin, lib, plugins and the rest of ${NEO4J_HOME}) stays owned by root and read-only for the
# server; Neo4j's image gives the whole home to the server's user instead. Only the certificates and the directories
# the server writes belong to the server's user, with no access for others; started as root, the configuration stays
# root's and the server's group reads it (protect_configuration). A server that does
# not run as root cannot take over the image's configuration, so it gets a private copy (mktemp creates it with mode
# 0700) and NEO4J_CONF, which neo4j and neo4j-admin read, points at it.
# A NEO4J_CONF given to the container names the configuration folder, as with Neo4j's image, where the server reads
# it. Here it is a read-only source like a mounted /conf: its files are copied into the configuration the server
# reads, the environment's settings are added to that copy, and the folder itself is never changed.
config_source=""
config_from_variable=""
if [ -n "${NEO4J_CONF:-}" ] && [ "$(realpath -m "${NEO4J_CONF}")" != "$(realpath -m "${NEO4J_HOME}/conf")" ]; then
    config_source="$(realpath -m "${NEO4J_CONF}")"
    config_from_variable="yes"
    if [ ! -d "${config_source}" ]; then
        echo >&2 "NEO4J_CONF names ${NEO4J_CONF}, which is not a directory."
        exit 1
    fi
    if [ -d /conf ] && [ "${config_source}" != "/conf" ] && [ "${cmd}" != "dump-config" ]; then
        echo >&2 "Warning: the files mounted at /conf are not used:" \
            "NEO4J_CONF names the configuration folder ${config_source}."
    fi
elif [ -d /conf ]; then
    config_source="/conf"
fi
readonly config_source
readonly config_from_variable
NEO4J_CONF="${NEO4J_HOME}/conf"
# DozerDB: the mark of this container's private files under /tmp (see remove_earlier_private_files).
private_prefix="dozerdb-$(hostname | tr -c 'A-Za-z0-9.\n-' '_')"
readonly private_prefix
remove_earlier_private_files
if running_as_root; then
    # The configuration is protected once it is complete (protect_configuration, below).
    for _owned in "${NEO4J_HOME}"/certificates "${NEO4J_HOME}"/run "${NEO4J_HOME}"/import; do
        # Only the image's own directories: after a restart of the same container, certificates is the link to a
        # mounted /ssl (made below), and the mounted certificates are never changed.
        if [ -L "${_owned}" ] || [ ! -d "${_owned}" ]; then
            debug_msg "leaving ${_owned} unchanged: not a directory of the image"
            continue
        fi
        debug_msg "giving ${_owned} recursively to ${userid}:${groupid}"
        give_to_server_user "${_owned}" u=rwX,go=
    done
    # Directories created by an earlier image were world-writable; the server's directories admit no other users.
    if ! secure_mode_enabled; then
        for _owned in /data /logs /metrics; do
            if [ -d "${_owned}" ]; then
                chmod o-rwx "${_owned}"
            fi
        done
    fi
else
    _private_conf="$(mktemp -d -t "${private_prefix}-conf.XXXXXXXXXX")"
    debug_msg "Copying ${NEO4J_CONF} to the private configuration directory ${_private_conf}"
    if [ -d "${NEO4J_CONF}" ]; then
        cp -R "${NEO4J_CONF}"/. "${_private_conf}"
    fi
    chmod -R u=rwX,go= "${_private_conf}"
    NEO4J_CONF="${_private_conf}"
fi
export NEO4J_CONF
readonly NEO4J_CONF
# DozerDB: a command run with docker exec does not inherit this NEO4J_CONF; the log names the folder to give it.
if ! running_as_root || [ -n "${config_from_variable}" ]; then
    echo "The server reads its configuration from ${NEO4J_CONF};" \
        "run neo4j-admin with docker exec --env NEO4J_CONF=${NEO4J_CONF} to use it."
fi

## == EXTRACT SECRETS FROM FILES ===
# DozerDB: the variables set from secret files are removed from the environment the server inherits (tini, the
# container's first process, keeps the container's own environment).
secret_variables=("NEO4J_AUTH")
# DozerDB: the files the _FILE variables name, left out of a NEO4J_CONF copy (copy_configuration_folder).
secret_files=()
# These environment variables are set by using docker secrets and they override their equivalent env vars
# They are suffixed with _FILE and prefixed by the name of the env var they should override
# e.g. NEO4J_AUTH_FILE will override the value of the NEO4J_AUTH
# It's best to do this first so that the secrets are available for the rest of the script
for variable_name in $(printenv | awk -F= '{print $1}'); do
  # Check if the variable ends with "_FILE" and starts with "NEO4J_"
  if [[ $variable_name == *"_FILE" &&
        $variable_name == "NEO4J_"* ]]; then
    # Create a new variable name by removing the "_FILE" suffix
    base_variable_name=${variable_name%_FILE}

    # Get the value of the _FILE variable
    secret_file_path="${!variable_name}"

    if is_readable "${secret_file_path}"; then
      # Read the secret value from the file
      secret_value=$(<"$secret_file_path")
    else
      # File not readable
      echo >&2 "The secret file '$secret_file_path' does not exist or is not readable. Make sure you have correctly configured docker secrets."
      exit 1
    fi
    # Assign the value to the new variable
    export "$base_variable_name"="$secret_value"
    secret_variables+=("${base_variable_name}")
    # DozerDB: the secret file, to leave out of a NEO4J_CONF copy.
    secret_files+=("${secret_file_path}")
  fi
done

# NEO4JLABS_PLUGINS has been renamed to NEO4J_PLUGINS, but we want the old name to work for now.
if [ -n "${NEO4JLABS_PLUGINS:-}" ];
then
    echo >&2 "NEO4JLABS_PLUGINS has been renamed to NEO4J_PLUGINS since Neo4j 5.0.0.
The old name will still work, but is likely to be deprecated in future releases."
    : ${NEO4J_PLUGINS:=${NEO4JLABS_PLUGINS:-}}
fi

# ==== CHECK FILE PERMISSIONS ON MOUNTED FOLDERS ====


# DozerDB: whether the hardened profile is asked for is read before anything is written to the configuration, from
# the variable or from the top-level neo4j.conf of the configuration's source (the folder NEO4J_CONF names, a mounted
# /conf, or the image's own configuration).
hardened=""
if hardened_profile "${config_source:-${NEO4J_HOME}/conf}"; then
    hardened="yes"
    debug_msg "The hardened profile is asked for"
    refuse_linked_configuration
fi
readonly hardened

# DozerDB: with the hardened profile a mounted /conf is read as a NEO4J_CONF folder is (copy_configuration_folder):
# the tree keeps its structure, links are followed with the rights of the server's user, and an entry that cannot
# be read as the server would read it stops the start. Without it, /conf is copied as Neo4j's image copies it.
if [ -n "${config_from_variable}" ] || { [ -n "${config_source}" ] && [ -n "${hardened}" ]; }; then
    check_mounted_folder_readable "${config_source}"
    copy_configuration_folder "${config_source}"
elif [ -n "${config_source}" ]; then
    check_mounted_folder_readable "${config_source}"
    rm -rf "${NEO4J_CONF}"/*
    debug_msg "Copying contents of ${config_source} to ${NEO4J_CONF}/*"
    # DozerDB: copies from the mounted /conf into the configuration the server reads (Neo4j's image copies into
    # ${NEO4J_HOME}/conf only), and a file that cannot be copied stops the start instead of leaving its settings out.
    _not_copied="$(find "${config_source}" -type f ! -exec cp --preserve=ownership,mode {} "${NEO4J_CONF}" \; -print -quit)"
    if [ -n "${_not_copied}" ]; then
        echo >&2 "The configuration file ${_not_copied} could not be copied; the start is stopped."
        exit 1
    fi
fi

if [ -d /ssl ]; then
    check_mounted_folder_readable "/ssl"
    rm -rf "${NEO4J_HOME}"/certificates
    ln -s /ssl "${NEO4J_HOME}"/certificates
fi

if [ -d /plugins ]; then
    if [[ -n "${NEO4J_PLUGINS:-}" ]]; then
        # We need write permissions to write the required plugins to /plugins
        debug_msg "Extra plugins were requested. Ensuring the mounted /plugins folder has the required write permissions."
        check_mounted_folder_writable_with_chown "/plugins"
    fi
    check_mounted_folder_readable "/plugins"
    : ${NEO4J_server_directories_plugins:="/plugins"}
fi

if [ -d /import ]; then
    check_mounted_folder_readable "/import"
    : ${NEO4J_server_directories_import:="/import"}
fi

if [ -d /metrics ] && [ -z "${NEO4J_server_directories_metrics:-}" ]; then
    # DozerDB's metrics are not edition-gated (Neo4j's image prepares /metrics for Enterprise only). The image
    # creates /metrics and the CSV exporter writes there by default, whether it is the container's own directory,
    # a volume or a bind mount, so it is made writable for the server's user like /data and /logs. A user ID that
    # cannot write the image's own /metrics (Neo4j's documented --user form mounts only /data and /logs) gets a
    # private directory instead: metrics are regenerable, and a mounted /metrics it cannot write is still refused.
    if ! running_as_root && [ ! -w /metrics ] && ! is_mount_point /metrics; then
        NEO4J_server_directories_metrics="$(mktemp -d -t "${private_prefix}-metrics.XXXXXXXXXX")"
        echo >&2 "Warning: /metrics is not writable for user ${userid} and is not a mounted folder;" \
            "CSV metrics are written to the private directory ${NEO4J_server_directories_metrics}" \
            "inside the container and are lost with it. Mount a /metrics folder this user can write to keep them."
    else
        check_mounted_folder_writable_with_chown "/metrics"
        NEO4J_server_directories_metrics="/metrics"
    fi
fi

if [ -d /logs ]; then
    check_mounted_folder_writable_with_chown "/logs"
    : ${NEO4J_server_directories_logs:="/logs"}
fi

if [ -d /data ]; then
    check_mounted_folder_writable_with_chown "/data"
    if [ -d /data/databases ]; then
        check_mounted_folder_writable_with_chown "/data/databases"
    fi
    if [ -d /data/dbms ]; then
        check_mounted_folder_writable_with_chown "/data/dbms"
    fi
    if [ -d /data/transactions ]; then
        check_mounted_folder_writable_with_chown "/data/transactions"
    fi
fi

if [ -d /licenses ]; then
    check_mounted_folder_readable "/licenses"
    : ${NEO4J_server_directories_licenses:="/licenses"}
fi


# ==== LOAD PLUGINS ====

if [[ -n "${NEO4J_PLUGINS:-}" ]]; then
  # NEO4J_PLUGINS should be a json array of plugins like '["graph-algorithms", "apoc", "streams", "graphql"]'
  install_neo4j_plugins
fi

# ==== RENAME LEGACY ENVIRONMENT CONF VARIABLES ====

# Env variable naming convention:
# - prefix NEO4J_
# - double underscore char '__' instead of single underscore '_' char in the setting name
# - underscore char '_' instead of dot '.' char in the setting name
# Example:
# NEO4J_server_tx__log_rotation_retention__policy env variable to set
#       server.tx_log.rotation.retention_policy setting

# we only need to override the configurations with a docker specific override.
# The other config renames will be taken care of inside Neo4j.
: ${NEO4J_db_tx__log_rotation_retention__policy:=${NEO4J_dbms_tx__log_rotation_retention__policy:-}}
: ${NEO4J_server_memory_pagecache_size:=${NEO4J_dbms_memory_pagecache_size:-}}
: ${NEO4J_server_default__listen__address:=${NEO4J_dbms_default__listen__address:-}}
if [ "${NEO4J_EDITION}" == "enterprise" ];
  then
   : ${NEO4J_server_discovery_advertised__address:=${NEO4J_causal__clustering_discovery__advertised__address:-}}
   : ${NEO4J_server_cluster_advertised__address:=${NEO4J_causal__clustering_transaction__advertised__address:-}}
   : ${NEO4J_server_cluster_raft_advertised__address:=${NEO4J_causal__clustering_raft__advertised__address:-}}
fi

# ==== SET CONFIGURATIONS ====

## == DOCKER SPECIFIC DEFAULT CONFIGURATIONS ===
## these should not override *any* configurations set by the user

debug_msg "Setting docker specific configuration overrides"
add_docker_default_to_conf "server.memory.pagecache.size" "512M"
add_docker_default_to_conf "server.default_listen_address" "0.0.0.0"
# DozerDB: a Bolt shutdown quiet period of 0 s unless the operator gives one (add_bolt_quiet_period_default).
add_bolt_quiet_period_default

# set enterprise only docker defaults
if [ "${NEO4J_EDITION}" == "enterprise" ];
then
    debug_msg "Setting docker specific Enterprise Edition overrides"
    add_docker_default_to_conf "server.discovery.advertised_address" "$(hostname):5000"
    add_docker_default_to_conf "server.cluster.advertised_address" "$(hostname):6000"
    add_docker_default_to_conf "server.cluster.raft.advertised_address" "$(hostname):7000"
    add_docker_default_to_conf "server.routing.advertised_address" "$(hostname):7688"
fi

## == ENVIRONMENT VARIABLE CONFIGURATIONS ===
## these override BOTH defaults and any existing values in the neo4j.conf file

# these are docker control envs that have the NEO4J_ prefix but we don't want to add to the config.
# DozerDB adds NEO4J_CONF, the configuration directory this script exports.
not_configs=("NEO4J_ACCEPT_LICENSE_AGREEMENT" "NEO4J_AUTH" "NEO4J_AUTH_PATH" "NEO4J_CONF" "NEO4J_DEBUG" "NEO4J_EDITION" \
             "NEO4J_HOME" "NEO4J_PLUGINS" "NEO4J_SHA256" "NEO4J_TARBALL" "NEO4J_DEPRECATION_WARNING")

# DozerDB: the variables written to the configuration as settings. Those that can hold a secret leave the
# environment before the server starts, and with the hardened profile all of them do (below).
setting_variables=()

debug_msg "Applying configuration settings that have been set using environment variables."
# list env variables with prefix NEO4J_ and create settings from them
for i in $( set | grep ^NEO4J_ | awk -F'=' '{print $1}' | sort -rn ); do
    if containsElement "$i" "${not_configs[@]}"; then
        continue
    fi

    # Skip env variables with suffix _FILE, these are docker secrets
    if [[ "$i" == *"_FILE" ]]; then
        continue
    fi

    # DozerDB: a variable whose setting part has no lower-case letter is not a setting (every Neo4j and plugin
    # setting has one). Kubernetes injects NEO4J_SERVICE_HOST, NEO4J_PORT, NEO4J_PORT_7687_TCP_ADDR and the like for a
    # Service named neo4j, and the server would refuse to start on such names. The name is logged, never the value.
    if [[ ! "${i#NEO4J_}" =~ [a-z] ]]; then
        echo "${i} is not a setting (its name has no lower-case letter) and is ignored."
        continue
    fi

    setting=$(echo "${i}" | sed 's|^NEO4J_||' | sed 's|_|.|g' | sed 's|\.\.|_|g')
    value=$(echo "${!i}")
    # Don't allow settings with no value or settings that start with a number (neo4j converts settings to env variables and you cannot have an env variable that starts with a number)
    if [[ -n ${value} ]]; then
        if [[ ! "${setting}" =~ ^[0-9]+.*$ ]]; then
            if containsElement "$i" "${secret_variables[@]}"; then
                add_env_setting_to_conf "${setting}" "${value}" "secret"
            else
                add_env_setting_to_conf "${setting}" "${value}"
            fi
            setting_variables+=("$i")
        else
            echo >&2 "WARNING: ${setting} not written to conf file. Settings that start with a number are not permitted."
        fi
    fi
done

# DozerDB: the completed configuration is closed to other users.
protect_configuration

# DozerDB: the profile was read from the top-level neo4j.conf of the source. The copy of a mounted /conf that
# Neo4j's image makes puts the files of sub-folders beside it, so a neo4j.conf of a sub-folder can bring the profile
# in after the checks it asks for were skipped; the start is stopped rather than run half hardened.
if [ -z "${hardened}" ] && hardened_profile "${NEO4J_CONF}"; then
    echo >&2 "dbms.security.hardened is set only by a file that the hardened profile does not read as neo4j.conf" \
        "(a neo4j.conf in a sub-folder of ${config_source:-the configuration}, or one behind a link that user" \
        "${userid} cannot follow); the start is stopped." \
        "Set it in the top-level neo4j.conf or as NEO4J_dbms_security_hardened=true."
    exit 1
fi

# ==== SET PASSWORD ====

# DozerDB: Neo4j's image starts the server with the umask of the container (0022), so that what the server writes
# into a mounted folder (logs, dumps, metrics) is readable on the host; that stays the default. With the hardened
# profile, files this script, neo4j-admin and the server create from here on (auth.ini among them) admit no other
# users. Plugins are installed above with the default umask, so the server's user can read them.
if [ -n "${hardened}" ]; then
    umask 0027
fi

if [[ -n "${NEO4J_AUTH_PATH:-}" ]]; then
    # Validate the existence of the password file
    if [ ! -f "${NEO4J_AUTH_PATH}" ]; then
        echo >&2 "The password file '${NEO4J_AUTH_PATH}' does not exist"
        exit 1
    fi
    # validate the password file is readable
    check_mounted_folder_readable "${NEO4J_AUTH_PATH}"

    debug_msg "Setting initial password from file ${NEO4J_AUTH_PATH}"
    set_initial_password "$(cat ${NEO4J_AUTH_PATH})"
else
    debug_msg "Setting initial password from environment"
    set_initial_password "${NEO4J_AUTH:-}"
fi

# ==== CLEANUP RUN FILE ====

if [ -f "${NEO4J_HOME}"/run/neo4j.pid ];
then
  rm "${NEO4J_HOME}"/run/neo4j.pid
fi

# ==== INVOKE NEO4J STARTUP ====

# DozerDB: the secret inputs have been applied (the initial password) or written to the configuration, so they leave
# the environment that tini, the server or the command are started with: NEO4J_AUTH, NEO4J_AUTH_PATH, the variables
# set from _FILE variables and the setting variables that can hold a secret (is_secret_variable). None of them is
# left in a process of the running container, whoever reads /proc/<pid>/environ. The other setting variables stay,
# as with Neo4j's image, which leaves them all: a plugin or a script may read one. With the hardened profile every
# setting variable leaves, so that a secret under a name this script does not recognise leaves too; the server
# reads its settings from the configuration. The control variables (NEO4J_HOME, NEO4J_CONF, NEO4J_EDITION,
# NEO4J_DEBUG, NEO4J_PLUGINS, the _FILE variables, which hold paths) and every variable that is not a setting
# always stay.
for _secret in "${secret_variables[@]}"; do
    unset "${_secret}"
done
for _setting in "${setting_variables[@]}"; do
    if [ -n "${hardened}" ] || is_secret_variable "${_setting}"; then
        unset "${_setting}"
    fi
done
unset NEO4J_AUTH_PATH

[ -f "${EXTENSION_SCRIPT:-}" ] && . ${EXTENSION_SCRIPT}

if [ "${cmd}" == "dump-config" ]; then
    if [ ! -d "/conf" ]; then
        echo >&2 "You must mount a folder to /conf so that the configuration file(s) can be dumped to there."
        exit 1
    fi
    check_mounted_folder_writable_with_chown "/conf"
    # DozerDB: a link in /conf where a file or folder of the configuration goes is removed first (parents before
    # their contents), and every file is replaced rather than written into, so that the copy, made as root in a root
    # start, never writes through a link left in a /conf folder that another user can write.
    while IFS= read -r -d '' _dumped; do
        if [ -L "/conf/${_dumped}" ]; then
            rm -f -- "/conf/${_dumped}"
        fi
    done < <(find "${NEO4J_CONF}" -mindepth 1 -printf '%P\0')
    cp --recursive --remove-destination "${NEO4J_CONF}"/* /conf
    echo "Config Dumped"
    exit 0
fi

# this prints out a command for us to run.
# the command is something like: `java ...[lots of java options]... neo4j.mainClass ...[some neo4j options]...`
# putting debug messages here causes the function to break
function get_neo4j_run_cmd {

    local extra_args=()

    if [ "${EXTENDED_CONF+"yes"}" == "yes" ]; then
        extra_args+=("--expand-commands")
    fi

    if running_as_root; then
        su-exec neo4j:neo4j neo4j console --dry-run "${extra_args[@]}"
    else
        neo4j console --dry-run "${extra_args[@]}"
    fi
}

if [ "${cmd}" == "neo4j" ]; then
    # separate declaration and use of get_neo4j_run_cmd so that error codes are correctly surfaced
    debug_msg "getting full neo4j run command"
    neo4j_console_cmd="$(get_neo4j_run_cmd)"
    debug_msg "${exec_cmd} ${neo4j_console_cmd}"
    eval ${exec_cmd} ${neo4j_console_cmd?:No Neo4j command was generated}
else
    debug_msg "${exec_cmd}" "$@"
    ${exec_cmd} "$@"
fi
