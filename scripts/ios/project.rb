#!/usr/bin/env ruby
# frozen_string_literal: true

# Describes the Xcode project: the app's sources and settings, its extensions
# and its tests. Running it again changes nothing; run it after adding or
# removing a Swift file, or after regenerating the stock Capacitor project.
#
#   ruby scripts/ios/project.rb            write ios/App/App.xcodeproj
#   ruby scripts/ios/project.rb --check    fail when the project or the bridge is out of date
#
# Needs the `xcodeproj` gem (it comes with CocoaPods); works on any system.
require 'fileutils'
require 'json'
require 'tmpdir'
require 'xcodeproj'

ROOT = File.expand_path('../..', __dir__)
IOS = File.join(ROOT, 'ios/App')
APP_ID = 'sh.brf.filex'

# Folder => what is built from it. `shared`: files of Shared/ it needs besides its own.
EXTENSIONS = {
  'Share' => { shared: %w[AppGroup ShareInbox], strings: true },
  'Files' => { shared: %w[AppGroup ServerClient FolderTree KeptFolders FolderSession] },
  'Notify' => { shared: %w[AppGroup PushMessage PushNotice] },
  'PhotoBackup' => { shared: %w[AppGroup ServerClient KeptFolders PushMessage Backup BackupPhotos UploadRequest],
                     strings: true, kit: true, target: '26.1' }
}.freeze

# The store takes three numbers; the build number grows with every pre-release
# as Android's versionCode does before its doubling (android/app/build.gradle).
def versions
  text = JSON.parse(File.read(File.join(ROOT, 'package.json')))['version']
  major, minor, patch, kind, number = text.match(/\A(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta|rc)\.(\d+))?\z/)&.captures
  raise "unreadable version #{text}" unless major

  stage = kind ? { 'alpha' => 0, 'beta' => 300, 'rc' => 600 }[kind] + number.to_i : 999
  ["#{major}.#{minor}.#{patch}", ((((major.to_i * 100) + minor.to_i) * 100) + patch.to_i) * 1000 + stage]
end

class Description
  def initialize(path)
    @project = Xcodeproj::Project.open(path)
    @app = @project.targets.find { |t| t.name == 'App' } or raise 'no App target'
    @marketing, @build = versions
  end

  def write
    clear
    @shared = folder('Shared', '*.swift')
    describe_app
    extensions = EXTENSIONS.map { |name, spec| [extension(name, spec), spec] }
    embed('Embed App Extensions', extensions.reject { |_, s| s[:kit] }.map(&:first), '13', '')
    embed('Embed ExtensionKit Extensions', extensions.select { |_, s| s[:kit] }.map(&:first), '16', '$(EXTENSIONS_FOLDER_PATH)')
    @tests = [tests('FilexTests', 'Tests', false), tests('FilexUITests', 'UITests', true)]
    @tests[0].source_build_phase.add_file_reference(@project.main_group['UITests/PushExample.swift'])
    @project.root_object.known_regions = %w[en Base tr]
    @project.root_object.attributes['TargetAttributes'] = nil
    @project.root_object.attributes.delete('TargetAttributes')
    predictable
    @project.save
    scheme
  end

  private

  # The same description gives the same file, whoever runs it. An id is made
  # from what an object says, so a random id inside one must not be there yet.
  def predictable
    proxies = @project.targets.flat_map(&:dependencies).to_h { |dependency| [dependency.target_proxy, dependency.target] }
    proxies.each_key { |proxy| proxy.container_portal = proxy.remote_global_id_string = '' }
    @project.predictabilize_uuids
    proxies.each do |proxy, target|
      proxy.container_portal = @project.root_object.uuid
      proxy.remote_global_id_string = target.uuid
    end
  end

  # Everything this script adds goes first, so a removed file leaves with it.
  def clear
    @app.dependencies.dup.each(&:remove_from_project)
    @app.build_phases.grep(Xcodeproj::Project::PBXCopyFilesBuildPhase).each do |phase|
      phase.files.dup.each(&:remove_from_project)
      phase.remove_from_project
    end
    (@project.targets - [@app]).each do |target|
      target.build_phases.each { |phase| phase.files.dup.each(&:remove_from_project) }
      reference = target.product_reference
      target.build_configuration_list.build_configurations.dup.each(&:remove_from_project)
      target.build_configuration_list.remove_from_project
      target.build_phases.dup.each(&:remove_from_project)
      target.remove_from_project
      reference&.remove_from_project
    end
    (%w[Shared Tests UITests] + EXTENSIONS.keys).each { |name| drop(@project.main_group[name]) }
    @project.objects.grep(Xcodeproj::Project::PBXContainerItemProxy).each(&:remove_from_project)
    group = @project.main_group['App']
    [@app.source_build_phase, @app.resources_build_phase].each do |phase|
      phase.files.dup.each do |file|
        name = file.file_ref&.display_name.to_s
        file.remove_from_project if file.file_ref.nil? || name.end_with?('.swift', '.xcprivacy') || name == 'InfoPlist.strings'
      end
    end
    group.children.dup.each do |child|
      drop(child) if child.display_name.end_with?('.swift', '.xcprivacy', '.entitlements') || child.display_name == 'InfoPlist.strings'
    end
  end

  def drop(reference)
    return unless reference

    reference.children.dup.each { |child| drop(child) } if reference.respond_to?(:children)
    reference.remove_from_project
  end

  def folder(name, pattern)
    group = @project.main_group[name] || @project.main_group.new_group(name, name)
    Dir.glob(File.join(IOS, name, pattern)).sort.to_h { |file| [File.basename(file), group.new_reference(File.basename(file))] }
  end

  def strings(name)
    group = @project.main_group[name]
    variant = group.new_variant_group('InfoPlist.strings')
    %w[en tr].each { |language| variant.new_reference("#{language}.lproj/InfoPlist.strings").name = language }
    variant
  end

  def describe_app
    sources = folder('App', '*.swift')
    (sources.values + @shared.values).each { |ref| @app.source_build_phase.add_file_reference(ref) }
    @privacy = @project.main_group['App'].new_reference('PrivacyInfo.xcprivacy')
    @project.main_group['App'].new_reference('App.entitlements')
    [@privacy, strings('App')].each { |ref| @app.resources_build_phase.add_file_reference(ref) }
    @app.build_configurations.each do |config|
      config.build_settings.merge!(version_settings, 'CODE_SIGN_ENTITLEMENTS' => 'App/App.entitlements',
                                                     'PRODUCT_BUNDLE_IDENTIFIER' => APP_ID)
    end
  end

  def version_settings
    { 'MARKETING_VERSION' => @marketing, 'CURRENT_PROJECT_VERSION' => @build.to_s }
  end

  def target(name, type, product, explicit)
    made = @project.new(Xcodeproj::Project::PBXNativeTarget)
    made.name = made.product_name = name
    made.product_type = type
    made.build_configuration_list = @project.new(Xcodeproj::Project::XCConfigurationList)
    made.build_configuration_list.default_configuration_name = 'Release'
    made.build_configuration_list.default_configuration_is_visible = '0'
    made.product_reference = @project.products_group.new_reference(product, :built_products)
    made.product_reference.explicit_file_type = explicit
    made.product_reference.last_known_file_type = nil
    made.product_reference.include_in_index = '0'
    [Xcodeproj::Project::PBXSourcesBuildPhase, Xcodeproj::Project::PBXFrameworksBuildPhase,
     Xcodeproj::Project::PBXResourcesBuildPhase].each { |phase| made.build_phases << @project.new(phase) }
    @project.targets << made
    made
  end

  def configure(made, settings)
    %w[Debug Release].each do |name|
      config = @project.new(Xcodeproj::Project::XCBuildConfiguration)
      config.name = name
      config.build_settings = { 'CODE_SIGN_STYLE' => 'Automatic', 'IPHONEOS_DEPLOYMENT_TARGET' => '16.0',
                                'PRODUCT_NAME' => '$(TARGET_NAME)', 'SWIFT_VERSION' => '5.0',
                                'TARGETED_DEVICE_FAMILY' => '1,2' }.merge(version_settings, settings)
      made.build_configuration_list.build_configurations << config
    end
  end

  def extension(name, spec)
    kind = spec[:kit] ? 'extensionkit-extension' : 'app-extension'
    made = target(name, "com.apple.product-type.#{kind}", "#{name}.appex", "wrapper.#{kind}")
    own = folder(name, '*.swift')
    @project.main_group[name].new_reference('Info.plist')
    (own.values + spec[:shared].map { |file| @shared.fetch("#{file}.swift") }).each { |ref| made.source_build_phase.add_file_reference(ref) }
    made.resources_build_phase.add_file_reference(@privacy)
    made.resources_build_phase.add_file_reference(strings(name)) if spec[:strings]
    configure(made, 'APPLICATION_EXTENSION_API_ONLY' => 'YES', 'CODE_SIGN_ENTITLEMENTS' => 'Filex.entitlements',
                    'INFOPLIST_FILE' => "#{name}/Info.plist", 'IPHONEOS_DEPLOYMENT_TARGET' => spec[:target] || '16.0',
                    'LD_RUNPATH_SEARCH_PATHS' => ['$(inherited)', '@executable_path/Frameworks', '@executable_path/../../Frameworks'],
                    'PRODUCT_BUNDLE_IDENTIFIER' => "#{APP_ID}.#{name}", 'SKIP_INSTALL' => 'YES')
    @app.add_dependency(made)
    made
  end

  def embed(name, targets, spot, path)
    phase = @app.new_copy_files_build_phase(name)
    phase.dst_subfolder_spec = spot
    phase.dst_path = path
    targets.each do |made|
      phase.add_file_reference(made.product_reference).settings = { 'ATTRIBUTES' => ['RemoveHeadersOnCopy'] }
    end
  end

  def tests(name, directory, ui)
    kind = ui ? 'ui-testing' : 'unit-test'
    made = target(name, "com.apple.product-type.bundle.#{kind}", "#{name}.xctest", 'wrapper.cfbundle')
    folder(directory, '*.swift').each_value { |ref| made.source_build_phase.add_file_reference(ref) }
    host = ui ? { 'TEST_TARGET_NAME' => 'App' } : { 'BUNDLE_LOADER' => '$(TEST_HOST)', 'TEST_HOST' => '$(BUILT_PRODUCTS_DIR)/App.app/App' }
    configure(made, host.merge('GENERATE_INFOPLIST_FILE' => 'YES', 'PRODUCT_BUNDLE_IDENTIFIER' => "#{APP_ID}.#{name}"))
    made.add_dependency(@app)
    made
  end

  def scheme
    made = Xcodeproj::XCScheme.new
    made.add_build_target(@app)
    @tests.each { |target| made.add_test_target(target) }
    made.set_launch_target(@app)
    made.save_as(@project.path, 'App', true)
  end
end

# Every method the page may call (src/native.ts) is written and registered in Swift.
def check_bridge
  contract = File.read(File.join(ROOT, 'src/native.ts')).split('export interface FilexNativePlugin {')[1].split("\n}")[0]
  wanted = contract.scan(/^  (\w+)\(/).flatten.uniq - ['addListener']
  swift = Dir.glob(File.join(IOS, 'App/*.swift')).map { |file| File.read(file) }.join
  written = swift.scan(/@objc func (\w+)\(_ call: CAPPluginCall\)/).flatten
  registered = swift.split('public let pluginMethods:')[1].split('].map')[0].scan(/"(\w+)"/).flatten
  problems = { 'not written' => wanted - written, 'not registered' => written - registered, 'registered twice or without a method' => registered - written }
  problems.reject! { |_, names| names.empty? }
  abort "iOS bridge: #{problems}" unless problems.empty?
  puts "bridge: #{wanted.size} methods of src/native.ts, #{written.size} written in Swift"
end

project = File.join(IOS, 'App.xcodeproj')
if ARGV.include?('--check')
  # In a copy with the same name, as the names of the objects come from it.
  same = Dir.mktmpdir do |dir|
    copy = File.join(dir, 'App.xcodeproj')
    FileUtils.cp_r(project, copy)
    Description.new(copy).write
    %w[project.pbxproj xcshareddata/xcschemes/App.xcscheme].all? { |file| FileUtils.identical?(File.join(project, file), File.join(copy, file)) }
  end
  abort 'ios/App/App.xcodeproj is out of date: ruby scripts/ios/project.rb' unless same
else
  Description.new(project).write
end
check_bridge
puts 'project: up to date'
