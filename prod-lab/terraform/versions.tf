# Which Terraform version and which "providers" (plugins) this project needs.
# A provider teaches Terraform how to talk to one platform: here Docker on this machine.
# The same project for AWS would use the "aws" provider instead, with the same workflow.
terraform {
  required_version = ">= 1.6"

  required_providers {
    docker = {
      source  = "kreuzwerker/docker"
      version = "~> 3.0"
    }
  }
}

provider "docker" {} # talks to the local Docker daemon
