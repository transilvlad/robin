// Skip reverse DNS for private clients, as Robin does, so benchmark connections
// do not wait on PTR lookups that cannot succeed.
const net_utils = require('haraka-net-utils')

exports.hook_lookup_rdns = function (next, connection) {
    if (net_utils.is_private_ip(connection.remote.ip)) return next(OK, connection.remote.ip)
    next()
}