package genki.sentinel.runs

import genki.dsl.docker.DockerContainer
import genki.dsl.docker.openDocker
import go.context.background
import go.time.sleep
import gokotlin.concurrent.*

// Removes the containers of a run: the agent labels them genki.run=<run id> (spec 01 constraints, DockerRunner.stageLabels).
// Used when a run ended without its agent cleaning up (cancel grace expired, connection lost) and at sentinel restart (spec 04).
interface ContainerCleaner {
    // Returns how many containers it removed. Never throws: no daemon means nothing to remove.
    fun removeRunContainers(runId: Long): Int
}

class DockerCleaner : ContainerCleaner {
    override fun removeRunContainers(runId: Long): Int {
        var removed = 0
        try {
            val docker = openDocker(background())
            try {
                // A removal the agent's own cancel watcher has started can still be running ("removal in progress" is an error here):
                // list again until nothing is left, a few times.
                var attempt = 0
                while (attempt < 10) {
                    val ids = docker.containersWithLabel("genki.run", runId.toString())
                    if (ids.isEmpty()) break
                    for (id in ids) {
                        try {
                            docker.remove(DockerContainer(id))
                            removed++
                        } catch (e: Exception) {
                            // gone already, or being removed
                        }
                    }
                    attempt++
                    sleep(200.milliseconds)
                }
            } finally {
                docker.close()
            }
        } catch (e: Exception) {
            // no docker daemon: no containers
        }
        return removed
    }
}

// For tests and for a Sentinel without Docker.
class NoCleaner : ContainerCleaner {
    override fun removeRunContainers(runId: Long): Int = 0
}
