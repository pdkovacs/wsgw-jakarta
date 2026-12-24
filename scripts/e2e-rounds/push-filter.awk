# Runs on the minikube node, on the log of the e2e app. Prints
#   P <time>   for every push answered by the gateway
#   E <line>   for every error
# No single quotes in this file: it is passed to awk inside a pair of them.

# The Go app:  "context status after span end"
# The Java app: "POST http://... -> <status>"
/context status after span end/ || /"message":"POST http/ {
    if (match($0, /"(time|@timestamp)":"[^"]*"/)) {
        split(substr($0, RSTART, RLENGTH), part, "\"")
        print "P", part[4]
        fflush()
    }
    next
}

/"level":"(error|fatal|panic|ERROR)"/ || /^panic:/ || /^fatal error:/ {
    print "E", substr($0, 1, 2000)
    fflush()
}
