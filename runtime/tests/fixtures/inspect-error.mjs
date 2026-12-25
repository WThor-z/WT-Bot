// Exercise Host error routing using real Pi stores and the real IPC loop.
// Only the test bot fails, after opening and binding its own database.
import { Chat } from "../../worker/dist/session.js"
import { Fault } from "../../worker/dist/protocol.js"

const open = Chat.prototype.open
Chat.prototype.open = async function (args) {
  const result = await open.call(this, args)
  if (args.config.botId === "broken") {
    this.inspect = async () => { throw new Fault("storage_error") }
  }
  return result
}
await import("../../worker/dist/index.js")
