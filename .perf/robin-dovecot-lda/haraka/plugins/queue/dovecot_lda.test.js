'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const plugin = require('./dovecot_lda')

global.OK = 'OK'
global.DENYSOFT = 'DENYSOFT'

test('delivers Haraka envelope addresses before accepting the message', async () => {
    const calls = []
    const connection = {
        transaction: {
            mail_from: { address: 'sender@example.com' },
            rcpt_to: [{ address: 'one@example.com' }, { address: 'two@example.com' }],
            message_stream: { get_data: (callback) => callback(Buffer.from('message')) },
        },
    }
    const context = {
        run_with_slot: (task) => task(),
        run_lda: async (...args) => calls.push(args),
    }
    const result = await new Promise((resolve) => plugin.hook_queue.call(context, resolve, connection))
    assert.equal(result, OK)
    assert.deepEqual(calls.map((args) => [args[1], args[2], args[3].toString()]), [
        ['sender@example.com', 'one@example.com', 'message'],
        ['sender@example.com', 'two@example.com', 'message'],
    ])
})

test('temporary delivery failures are not accepted', async () => {
    const connection = {
        transaction: {
            mail_from: { address: '' },
            rcpt_to: [{ address: 'one@example.com' }],
            message_stream: { get_data: (callback) => callback(Buffer.from('message')) },
        },
        logerror: () => {},
    }
    const context = {
        run_with_slot: (task) => task(),
        run_lda: async () => { throw new Error('delivery failed') },
    }
    const [result, message] = await new Promise((resolve) =>
        plugin.hook_queue.call(context, (...args) => resolve(args), connection))
    assert.equal(result, DENYSOFT)
    assert.match(message, /delivery failed/)
})
