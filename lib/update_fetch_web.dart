import 'dart:js_interop';

@JS('mytifyBridge.updateReleases')
external JSPromise<JSString> _releases(JSNumber page);

Future<String> fetchReleasePage(int page) async =>
    (await _releases(page.toJS).toDart).toDart;
