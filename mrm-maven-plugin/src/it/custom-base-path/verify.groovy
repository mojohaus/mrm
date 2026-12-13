// The nested invoker run passes even when a project errors before its build starts, so check its reports.
def reportsDir = new File(basedir, 'target/invoker-reports')
assert reportsDir.isDirectory()
def reports = reportsDir.listFiles().findAll { it.name.startsWith('BUILD-') }
def results = reports.collectEntries {
    def job = new groovy.xml.XmlSlurper().parse(it)
    [(job.@project.text().replace('\\', '/')): job.@result.text()]
}
assert results == ['resolve/pom.xml': 'success']
