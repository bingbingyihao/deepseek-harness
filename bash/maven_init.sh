echo 'export MAVEN_HOME=/opt/apache-maven-3.9.3' >> ~/.bashrc
echo 'export PATH=$MAVEN_HOME/bin:$PATH' >> ~/.bashrc
source ~/.bashrc

mvn -version
