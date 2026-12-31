require 'xcodeproj'

original_path, test_path, probe_path, names, expected_counts = ARGV
abort 'Expected original, test and probe projects, phase names and coverage' unless expected_counts

def phases(path)
  Xcodeproj::Project.open(path).targets.flat_map(&:shell_script_build_phases).to_h do |phase|
    [phase.uuid, [phase.name, phase.shell_script]]
  end
end

phase_names = names.split("\n")
expected = expected_counts.split(',').map { |value| Integer(value) }
original = phases(original_path)
isolated = phases(test_path)
abort 'Shell phase identities changed' unless original.keys.sort == isolated.keys.sort

counts = phase_names.map { |name| original.values.count { |phase_name, _| phase_name == name } }
abort "Unexpected fixture coverage: #{counts.join(',')}" unless counts == expected

skip = 'echo "Jenkins isolated: skipping symbol upload"'
probe = Xcodeproj::Project.new(probe_path)
target = probe.new_aggregate_target('SymbolIsolation')

isolated.each do |id, (name, script)|
  old_name, old_script = original.fetch(id)
  abort "Shell phase #{id} changed its name" unless name == old_name
  if phase_names.include?(name)
    abort "Phase #{name} was already skipped in the fixture" if old_script == skip
    abort "Phase #{name} still contains its original command" unless script == skip
    target.new_shell_script_build_phase(name).shell_script = script
  else
    abort "Unrelated shell phase #{name} changed" unless script == old_script
  end
end

probe.save
puts "Selected phases: #{phase_names.zip(counts).map { |name, count| "#{name}=#{count}" }.join(', ')}"
