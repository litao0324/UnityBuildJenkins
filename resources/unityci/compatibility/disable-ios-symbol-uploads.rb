require 'xcodeproj'

project_path, phase_names = ARGV
abort 'Expected the exported Xcode project and the symbol phase names' unless project_path && phase_names

disabled_names = phase_names.split("\n")
project = Xcodeproj::Project.open(project_path)
disabled = project.targets.flat_map(&:shell_script_build_phases).select do |phase|
  disabled_names.include?(phase.name)
end

disabled.each do |phase|
  phase.shell_script = 'echo "Jenkins isolated: skipping symbol upload"'
end

project.save unless disabled.empty?
puts "Disabled isolated symbol phases (#{disabled.size}): #{disabled.map(&:name).uniq.join(', ')}"
