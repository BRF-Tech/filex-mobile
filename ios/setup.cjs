// Run after regenerating the stock Capacitor project: node ios/setup.cjs
// Reuse Capacitor's parser; keep the generated project diff local to the added objects.
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const xcode = require('xcode');
const plist = require('plist');
const root = path.join(__dirname, 'App');
const project = path.join(root, 'App.xcodeproj/project.pbxproj');
const version = require('../package.json').version;
const group = 'group.sh.brf.filex';
const app = '504EC3031FED79650016851F';
const id = n => 'F11E0000000000000000' + String(n).padStart(4, '0');
const sources = ['FilexNativePlugin.swift', 'ShareInbox.swift', 'SharedFiles.swift', 'Downloads.swift'];
const read = file => fs.readFileSync(path.join(root, file), 'utf8');
const write = (file, data) => fs.writeFileSync(path.join(root, file), plist.build(data) + '\n');
const check = process.argv.includes('--check');
let text = fs.readFileSync(project, 'utf8').replaceAll('\r\n', '\n');
if (!check && !text.includes(id(1))) {
  const insert = (before, lines) => {
    assert.equal(text.split(before).length, 2, before);
    text = text.replace(before, lines.join('\n') + '\n' + before);
  };
  const objects = [];
  const obj = (n, isa, data) => objects.push(`\t\t${id(n)} = {isa = ${isa}; ${data} };`);
  const ref = (n, type, file) => obj(n, 'PBXFileReference', `lastKnownFileType = ${type}; path = ${file}; sourceTree = "<group>";`);
  const build = (n, file) => obj(n, 'PBXBuildFile', `fileRef = ${id(file)};`);
  const links = list => list.map(n => `\t\t\t\t${id(n)},`);
  const phase = 'buildActionMask = 2147483647; runOnlyForDeploymentPostprocessing = 0;';
  sources.forEach((file, i) => { ref(20+i, 'sourcecode.swift', file); build(30+i, 20+i); });
  ref(24, 'text.xml', 'PrivacyInfo.xcprivacy');
  build(34, 24);
  ref(25, 'sourcecode.swift', 'ShareViewController.swift');
  build(35, 25);
  build(36, 21);
  build(37, 24);
  obj(1, 'PBXNativeTarget', `buildConfigurationList = ${id(2)}; buildPhases = (${id(3)}, ${id(4)}, ); buildRules = (); dependencies = (); name = Share; productName = Share; productReference = ${id(5)}; productType = "com.apple.product-type.app-extension";`);
  obj(2, 'XCConfigurationList', `buildConfigurations = (${id(6)}, ${id(7)}, ); defaultConfigurationIsVisible = 0; defaultConfigurationName = Release;`);
  obj(3, 'PBXSourcesBuildPhase', `${phase} files = (${id(35)}, ${id(36)}, );`);
  obj(4, 'PBXResourcesBuildPhase', `${phase} files = (${id(37)}, );`);
  obj(5, 'PBXFileReference', 'explicitFileType = "wrapper.app-extension"; path = Share.appex; sourceTree = BUILT_PRODUCTS_DIR;');
  for (const [i, name] of ['Debug', 'Release'].entries()) {
    obj(6+i, 'XCBuildConfiguration', `name = ${name}; buildSettings = {
\t\t\tAPPLICATION_EXTENSION_API_ONLY = YES;
\t\t\tCODE_SIGN_ENTITLEMENTS = Filex.entitlements;
\t\t\tCODE_SIGN_STYLE = Automatic;
\t\t\tCURRENT_PROJECT_VERSION = 1;
\t\t\tINFOPLIST_FILE = Share/Info.plist;
\t\t\tIPHONEOS_DEPLOYMENT_TARGET = 16.0;
\t\t\tLD_RUNPATH_SEARCH_PATHS = ("$(inherited)", "@executable_path/Frameworks", "@executable_path/../../Frameworks", );
\t\t\tMARKETING_VERSION = ${version};
\t\t\tPRODUCT_BUNDLE_IDENTIFIER = sh.brf.filex.Share;
\t\t\tPRODUCT_NAME = "$(TARGET_NAME)";
\t\t\tSKIP_INSTALL = YES;
\t\t\tSWIFT_VERSION = 5.0;
\t\t\tTARGETED_DEVICE_FAMILY = "1,2";
\t\t};`);
  }
  obj(8, 'PBXGroup', `children = (${id(25)}, ); path = Share; sourceTree = "<group>";`);
  obj(9, 'PBXContainerItemProxy', `containerPortal = 504EC2FC1FED79650016851F; proxyType = 1; remoteGlobalIDString = ${id(1)}; remoteInfo = Share;`);
  obj(10, 'PBXTargetDependency', `target = ${id(1)}; targetProxy = ${id(9)};`);
  obj(11, 'PBXCopyFilesBuildPhase', `${phase} dstPath = ""; dstSubfolderSpec = 13; files = (${id(12)}, ); name = "Embed App Extensions";`);
  obj(12, 'PBXBuildFile', `fileRef = ${id(5)}; settings = {ATTRIBUTES = (RemoveHeadersOnCopy, ); };`);
  const sections = new Map();
  for (const object of objects) {
    const kind = object.match(/isa = (\w+);/)[1];
    if (!sections.has(kind)) sections.set(kind, []);
    sections.get(kind).push(object);
  }
  for (const [kind, entries] of sections) {
    const end = `/* End ${kind} section */`;
    if (text.includes(end)) insert(end, entries);
    else insert('/* Begin PBXBuildFile section */', [`/* Begin ${kind} section */`, ...entries, end, '']);
  }
  for (const [anchor, list] of Object.entries({
    '504EC3051FED79650016851F /* Products */,': [8], '504EC3041FED79650016851F /* App.app */,': [5],
    '9575E846302683BC004C1ED7 /* CapacitorView.swift */,': [20,21,22,23,24],
    '9575E847302683C1004C1ED7 /* CapacitorView.swift in Sources */,': [30,31,32,33],
    '504EC3121FED79650016851F /* LaunchScreen.storyboard in Resources */,': [34],
  })) insert('\t\t\t\t'+anchor, links(list));
  insert('\t\t\t);\n\t\t};\n/* End PBXProject section */', links([1]));
  insert('\t\t\t);\n\t\t\tbuildRules = (', links([11]));
  insert('\t\t\t);\n\t\t\tname = App;', links([10]));
  text = text.replaceAll('MARKETING_VERSION = 1.0;', `MARKETING_VERSION = ${version};`)
    .replaceAll('INFOPLIST_FILE = App/Info.plist;', 'CODE_SIGN_ENTITLEMENTS = Filex.entitlements;\n\t\t\t\tINFOPLIST_FILE = App/Info.plist;');
  write('Filex.entitlements', {'com.apple.security.application-groups': [group]});
  write('Share/Info.plist', {
    CFBundleDisplayName: 'Upload to filex', CFBundleExecutable: '$(EXECUTABLE_NAME)',
    CFBundleIdentifier: '$(PRODUCT_BUNDLE_IDENTIFIER)', CFBundleInfoDictionaryVersion: '6.0',
    CFBundleName: '$(PRODUCT_NAME)', CFBundlePackageType: 'XPC!',
    CFBundleShortVersionString: '$(MARKETING_VERSION)', CFBundleVersion: '$(CURRENT_PROJECT_VERSION)',
    NSExtension: {NSExtensionPointIdentifier: 'com.apple.share-services',
      NSExtensionPrincipalClass: '$(PRODUCT_MODULE_NAME).ShareViewController',
      NSExtensionAttributes: {NSExtensionActivationRule: {
        NSExtensionActivationSupportsFileWithMaxCount: 32, NSExtensionActivationSupportsImageWithMaxCount: 32,
        NSExtensionActivationSupportsMovieWithMaxCount: 32}}}
  });
  write('App/PrivacyInfo.xcprivacy', {NSPrivacyTracking: false, NSPrivacyTrackingDomains: [], NSPrivacyCollectedDataTypes: [],
    NSPrivacyAccessedAPITypes: [['FileTimestamp','C617.1'], ['UserDefaults','CA92.1']].map(([category, reason]) => ({
      NSPrivacyAccessedAPIType: 'NSPrivacyAccessedAPICategory'+category, NSPrivacyAccessedAPITypeReasons: [reason]}))});
  fs.writeFileSync(project, text);
}
const objects = xcode.project(project).parseSync().hash.project.objects;
const key = item => item.value ?? item;
const host = objects.PBXNativeTarget[app];
const share = objects.PBXNativeTarget[id(1)];
assert.equal(share.name, 'Share');
assert.equal(objects.PBXTargetDependency[key(host.dependencies[0])].target, id(1));
assert(host.buildPhases.some(item => key(item) === id(11)));
assert.equal(objects.PBXCopyFilesBuildPhase[id(11)].dstSubfolderSpec, 13);
for (const target of [host, share]) {
  const settings = objects.XCConfigurationList[target.buildConfigurationList].buildConfigurations;
  for (const value of settings.map(key)) {
    const cfg = objects.XCBuildConfiguration[value].buildSettings;
    assert.equal(cfg.MARKETING_VERSION, version);
    assert.deepEqual(plist.parse(read(cfg.CODE_SIGN_ENTITLEMENTS))['com.apple.security.application-groups'], [group]);
    const info = plist.parse(read(cfg.INFOPLIST_FILE));
    if (target === share) assert.equal(info.NSExtension.NSExtensionPointIdentifier, 'com.apple.share-services');
    else assert(info.NSFaceIDUsageDescription && info.CFBundleDocumentTypes);
  }
  const phase = objects.PBXSourcesBuildPhase[key(target.buildPhases[0])];
  const files = phase.files.map(key).map((value) => objects.PBXFileReference[objects.PBXBuildFile[value].fileRef].path);
  for (const name of target === host ? sources : ['ShareInbox.swift','ShareViewController.swift']) assert(files.includes(name));
  for (const file of files) read((file === 'ShareViewController.swift' ? 'Share/' : 'App/') + file);
}
assert.equal(plist.parse(read('App/PrivacyInfo.xcprivacy')).NSPrivacyTracking, false);
console.log('App + Share target, embedding, sources, manifests and entitlements OK');
const plugin = read('App/FilexNativePlugin.swift');
const contract = read('../../src/native.ts').split('export interface FilexNativePlugin {')[1].split('\n}')[0];
const methods = [...contract.matchAll(/^  (\w+)\(/gm)].map(m => m[1]).filter(name => name !== 'addListener').sort();
assert.deepEqual([...plugin.matchAll(/@objc func (\w+)\(/g)].map(m => m[1]).sort(), methods);
const registration = plugin.split('public let pluginMethods:')[1].split('].map')[0];
for (const name of methods) assert(registration.includes(JSON.stringify(name)), name);
assert.deepEqual(objects.PBXProject['504EC2FC1FED79650016851F'].targets.map(key), [app, id(1)]);
console.log(methods.length + ' bridge names matched src/native.ts');
