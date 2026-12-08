#!/bin/sh
mkdir -p out lib
echo "Place MySQL Connector/J .jar inside the lib folder."
javac -cp 'lib/*' -d out src/lostlink/*.java && java -Dlostlink.jdbc=true -cp 'out:lib/*' lostlink.LostLinkApp
