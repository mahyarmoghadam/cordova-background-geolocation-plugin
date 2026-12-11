// Run: npm test
const test = require('node:test');
const assert = require('node:assert');
const Module = require('node:module');

const calls = [];
const stubs = {
  'cordova/exec': (success, failure, service, action, args) => {
    calls.push({ service, action, args });
    success();
  },
  'cordova/channel': { deviceready: { subscribe() {} } },
};
const load = Module._load;
Module._load = function (request, ...rest) {
  return request in stubs ? stubs[request] : load.call(this, request, ...rest);
};
const BackgroundGeolocation = require('../www/BackgroundGeolocation.js');
Module._load = load;

test('stop() sends no reason', async () => {
  calls.length = 0;
  await BackgroundGeolocation.stop();
  assert.deepStrictEqual(calls, [{ service: 'BackgroundGeolocation', action: 'stop', args: [] }]);
});

test("stop('user') forwards the reason to native", async () => {
  calls.length = 0;
  await BackgroundGeolocation.stop('user');
  assert.deepStrictEqual(calls, [{ service: 'BackgroundGeolocation', action: 'stop', args: ['user'] }]);
});
