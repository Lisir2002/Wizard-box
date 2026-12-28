package com.wizard.wmb.linux.qemu

/** Guest Agent 正式协议的常量与流帧约定，帧头编解码见 [WagProtocol]。 */
object GuestAgentProtocol {
    const val PROTOCOL_VERSION = 1
    const val CLIENT_VERSION = "wmb-phase1"

    const val TYPE_HELLO = WagProtocol.TYPE_HELLO
    const val TYPE_HELLO_ACK = WagProtocol.TYPE_HELLO_ACK
    const val TYPE_REQUEST = WagProtocol.TYPE_REQUEST
    const val TYPE_RESPONSE = WagProtocol.TYPE_RESPONSE
    const val TYPE_STREAM_DATA = 5
    const val TYPE_STREAM_END = 6
    const val TYPE_EVENT = 7
    const val TYPE_PING = WagProtocol.TYPE_PING
    const val TYPE_PONG = WagProtocol.TYPE_PONG

    const val FLAG_STDIN = 0x0001
    const val MAX_STREAM_PAYLOAD = 64 * 1024

    const val METHOD_AGENT_HELLO = "agent.hello"
    const val METHOD_AGENT_PING = "agent.ping"
    const val METHOD_SYSTEM_INFO = "system.info"
    const val METHOD_SYSTEM_SYNC_CLOCK = "system.syncClock"
    const val METHOD_SYSTEM_SHUTDOWN = "system.shutdown"
    const val METHOD_EXEC_RUN = "exec.run"
    const val METHOD_EXEC_START = "exec.start"
    const val METHOD_EXEC_WRITE = "exec.write"
    const val METHOD_EXEC_RESIZE = "exec.resize"
    const val METHOD_EXEC_SIGNAL = "exec.signal"
    const val METHOD_JOB_LIST = "job.list"
    const val METHOD_JOB_STATUS = "job.status"
    const val METHOD_JOB_ATTACH = "job.attach"
    const val METHOD_JOB_WAIT = "job.wait"
    const val METHOD_FS_STAT = "fs.stat"
    const val METHOD_FS_LIST = "fs.list"
    const val METHOD_FS_READ = "fs.read"
    const val METHOD_FS_WRITE = "fs.write"
    const val METHOD_FS_RENAME = "fs.rename"
    const val METHOD_FS_DELETE = "fs.delete"
    const val METHOD_FS_MKDIR = "fs.mkdir"
    const val METHOD_SERVICE_LIST = "service.list"
    const val METHOD_SERVICE_STATUS = "service.status"
    const val METHOD_SERVICE_ACTION = "service.action"
    const val METHOD_SERVICE_LOGS = "service.logs"
    const val METHOD_PACKAGE_INDEX = "package.index"
    const val METHOD_PACKAGE_QUERY = "package.query"
    const val METHOD_PROC_LIST = "proc.list"
    const val METHOD_NET_LISTEN = "net.listen"
    const val METHOD_NET_LISTENERS = "net.listeners"
    const val METHOD_NET_RELAY = "net.relay"
    const val METHOD_NET_RELAY_STOP = "net.relayStop"
    const val METHOD_NET_RELAY_LIST = "net.relayList"
    const val METHOD_SHARE_STATUS = "share.status"
    const val METHOD_SHARE_REMOUNT = "share.remount"
}